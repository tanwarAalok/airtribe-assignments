package com.airtribe.walletledger.recon;

import com.airtribe.walletledger.ledger.Pg;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.*;

/**
 * Nightly books check. Reports, never fixes.
 *
 * Runs every check in ONE REPEATABLE READ transaction: all checks see the same snapshot, so a transfer
 * committed mid-run can't make check 1 and check 3 disagree. Only one run at a time: the transaction
 * starts with SELECT ... FOR UPDATE NOWAIT on the job's row in job_locks.
 */
@Component
public class ReconciliationJob {
    public record Issue(String check, Long entityId, Long expected, Long actual, Long causedByTransferId) {}
    public record Run(long runId, String status, int checksRun, int problemCount, int issueCount) {}

    public static final String GLOBAL = "LEDGER_BALANCED";
    public static final String TRANSFER = "TRANSFER_BALANCED";
    public static final String STORED = "STORED_BALANCE_MATCHES";
    public static final String OVERDRAFT = "NO_WALLET_OVERDRAFT";
    public static final String NO_ENTRIES = "TRANSFER_HAS_ENTRIES";
    public static final String ORPHAN = "ENTRY_HAS_TRANSFER";

    private static final String NET = "SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE -amount END)";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public ReconciliationJob(JdbcTemplate jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** @return the run, or empty if another run holds the lock. */
    public Optional<Run> run() {
        try {
            return Optional.ofNullable(tx.execute(s -> doRun()));
        } catch (DataAccessException e) {
            if (Pg.lockNotAvailable(e)) return Optional.empty(); // another run holds the job lock
            throw e;
        }
    }

    private Run doRun() {
        jdbc.queryForObject("SELECT id FROM job_locks WHERE job_name = 'reconciliation' FOR UPDATE NOWAIT", Long.class);
        OffsetDateTime startedAt = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
        jdbc.update("UPDATE job_locks SET last_started_at = ? WHERE job_name = 'reconciliation'", startedAt);

        List<Issue> issues = new ArrayList<>();

        // 2. Every transfer balances (run first: its result explains symptoms found by the other checks).
        List<Long> unbalanced = new ArrayList<>();
        jdbc.query("SELECT transfer_id, "
                + "COALESCE(SUM(amount) FILTER (WHERE direction = 'DEBIT'), 0) AS debits, "
                + "COALESCE(SUM(amount) FILTER (WHERE direction = 'CREDIT'), 0) AS credits "
                + "FROM ledger_entries GROUP BY transfer_id HAVING " + NET + " <> 0 ORDER BY transfer_id", rs -> {
            long id = rs.getLong(1);
            unbalanced.add(id);
            issues.add(new Issue(TRANSFER, id, rs.getLong("debits"), rs.getLong("credits"), null));
        });
        Long firstUnbalanced = unbalanced.isEmpty() ? null : unbalanced.get(0);

        // Accounts touched by an unbalanced transfer: their balance mismatches are symptoms, not new problems.
        Map<Long, Long> touchedBy = new HashMap<>();
        if (!unbalanced.isEmpty()) {
            Object[] ids = unbalanced.toArray();
            jdbc.query("SELECT id, from_account_id, to_account_id FROM transfers WHERE id = ANY (?) ORDER BY id DESC",
                    ps -> ps.setArray(1, ps.getConnection().createArrayOf("bigint", ids)),
                    rs -> {
                        touchedBy.put(rs.getLong(2), rs.getLong(1));
                        touchedBy.put(rs.getLong(3), rs.getLong(1));
                    });
        }

        // 1. Everything balances: total debits = total credits.
        jdbc.query("SELECT COALESCE(SUM(amount) FILTER (WHERE direction = 'DEBIT'), 0), "
                + "COALESCE(SUM(amount) FILTER (WHERE direction = 'CREDIT'), 0) FROM ledger_entries", rs -> {
            long debits = rs.getLong(1), credits = rs.getLong(2);
            if (debits != credits) issues.add(new Issue(GLOBAL, null, debits, credits, firstUnbalanced));
        });

        // 3. Stored balance = balance computed from entries.  4. No user wallet's computed balance < 0.
        jdbc.query("SELECT a.id, a.kind, a.balance, COALESCE(e.net, 0) AS computed FROM accounts a "
                + "LEFT JOIN (SELECT account_id, " + NET + " AS net FROM ledger_entries GROUP BY account_id) e "
                + "ON e.account_id = a.id "
                + "WHERE a.balance <> COALESCE(e.net, 0) OR (a.kind = 'USER_WALLET' AND COALESCE(e.net, 0) < 0) "
                + "ORDER BY a.id", rs -> {
            long id = rs.getLong("id"), stored = rs.getLong("balance"), computed = rs.getLong("computed");
            Long cause = touchedBy.get(id);
            if (stored != computed) issues.add(new Issue(STORED, id, computed, stored, cause));
            if ("USER_WALLET".equals(rs.getString("kind")) && computed < 0) issues.add(new Issue(OVERDRAFT, id, 0L, computed, cause));
        });

        // 5a. Every posted transfer has entries.
        jdbc.query("SELECT t.id FROM transfers t WHERE t.status IN ('POSTED', 'REVERSED') "
                + "AND NOT EXISTS (SELECT 1 FROM ledger_entries e WHERE e.transfer_id = t.id) ORDER BY t.id",
                rs -> { issues.add(new Issue(NO_ENTRIES, rs.getLong(1), null, null, null)); });

        // 5b. Every entry has a transfer (the FK makes this impossible unless someone bypasses it).
        jdbc.query("SELECT e.id FROM ledger_entries e LEFT JOIN transfers t ON t.id = e.transfer_id WHERE t.id IS NULL ORDER BY e.id",
                rs -> { issues.add(new Issue(ORPHAN, rs.getLong(1), null, null, null)); });

        int problems = (int) issues.stream().filter(i -> i.causedByTransferId() == null).count();
        String status = issues.isEmpty() ? "OK" : "MISMATCH";
        Long runId = jdbc.queryForObject("INSERT INTO reconciliation_runs "
                        + "(started_at, finished_at, status, checks_run, problem_count, issue_count) "
                        + "VALUES (?, clock_timestamp(), ?, 6, ?, ?) RETURNING id",
                Long.class, startedAt, status, problems, issues.size());
        for (Issue i : issues) {
            jdbc.update("INSERT INTO reconciliation_issues (run_id, check_name, entity_id, expected, actual, caused_by_transfer_id) "
                    + "VALUES (?, ?, ?, ?, ?, ?)", runId, i.check(), i.entityId(), i.expected(), i.actual(), i.causedByTransferId());
        }
        return new Run(runId, status, 6, problems, issues.size());
    }
}
