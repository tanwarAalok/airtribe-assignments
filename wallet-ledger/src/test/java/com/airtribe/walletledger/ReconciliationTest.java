package com.airtribe.walletledger;

import com.airtribe.walletledger.recon.ReconciliationJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Milestone 4 acceptance: 10,000 transfers, three corruptions, exactly three problems reported. */
class ReconciliationTest extends IntegrationTest {
    @Autowired
    ReconciliationJob job;
    @Autowired
    TransactionTemplate tx;

    @Test
    void reportsExactlyTheThreeCorruptions() throws Exception {
        loadSeedFunction();
        jdbc.queryForObject("SELECT seed_demo_data(50, 100, 10000)", String.class);

        Res clean = post("/admin/reconciliation/run", Map.of());
        assertThat(clean.status()).isEqualTo(202);
        assertThat(clean.body().get("status").asText()).isEqualTo("OK");

        // Pick three unrelated targets from the seeded peer transfers.
        List<Map<String, Object>> peers = jdbc.queryForList(
                "SELECT id, from_account_id, to_account_id FROM transfers WHERE type = 'PEER' AND note = 'seed payment' ORDER BY id DESC LIMIT 50");
        Map<String, Object> t1 = peers.get(0);
        Map<String, Object> t2 = peers.stream().filter(p -> disjoint(p, t1)).findFirst().orElseThrow();
        long wallet = jdbc.queryForObject("SELECT id FROM accounts WHERE kind = 'USER_WALLET' AND id NOT IN (?, ?, ?, ?) "
                        + "AND balance > 0 ORDER BY id DESC LIMIT 1", Long.class,
                t1.get("from_account_id"), t1.get("to_account_id"), t2.get("from_account_id"), t2.get("to_account_id"));
        long t1Id = (Long) t1.get("id"), t2Id = (Long) t2.get("id");

        Map<String, Object> t1Debit = jdbc.queryForMap("SELECT id, amount FROM ledger_entries WHERE transfer_id = ? AND direction = 'DEBIT'", t1Id);
        Map<String, Object> t2Credit = jdbc.queryForMap("SELECT * FROM ledger_entries WHERE transfer_id = ? AND direction = 'CREDIT'", t2Id);
        long walletBalance = jdbc.queryForObject("SELECT balance FROM accounts WHERE id = ?", Long.class, wallet);

        // Corrupt behind the app's back. session_replication_role=replica switches off triggers (append-only guard)
        // and FK checks for this one connection, as a DBA with superuser could.
        asSuperuser("UPDATE ledger_entries SET amount = amount + 777 WHERE id = " + t1Debit.get("id"),
                "DELETE FROM ledger_entries WHERE id = " + t2Credit.get("id"),
                "UPDATE accounts SET balance = balance + 12345 WHERE id = " + wallet);
        try {
            Res run = post("/admin/reconciliation/run", Map.of());
            assertThat(run.status()).isEqualTo(202);
            assertThat(run.body().get("status").asText()).isEqualTo("MISMATCH");
            assertThat(run.body().get("problem_count").asInt()).isEqualTo(3);

            Res report = get("/admin/reconciliation/runs/" + run.body().get("run_id").asLong());
            Set<String> problems = toSet(report, true);
            assertThat(problems).containsExactlyInAnyOrder(
                    ReconciliationJob.TRANSFER + ":" + t1Id,
                    ReconciliationJob.TRANSFER + ":" + t2Id,
                    ReconciliationJob.STORED + ":" + wallet);
            // The symptoms are recorded too, each pointing at the unbalanced transfer that explains it.
            assertThat(toSet(report, false)).contains(ReconciliationJob.GLOBAL + ":null");
        } finally {
            asSuperuser("UPDATE ledger_entries SET amount = " + t1Debit.get("amount") + " WHERE id = " + t1Debit.get("id"),
                    "INSERT INTO ledger_entries (transfer_id, account_id, direction, amount, created_at) VALUES ("
                            + t2Id + ", " + t2Credit.get("account_id") + ", 'CREDIT', " + t2Credit.get("amount") + ", now())",
                    "UPDATE accounts SET balance = " + walletBalance + " WHERE id = " + wallet);
        }
        assertThat(post("/admin/reconciliation/run", Map.of()).body().get("status").asText()).isEqualTo("OK");
    }

    @Test
    void onlyOneRunAtATime() throws Exception {
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        Thread holder = new Thread(() -> {
            try {
                tx.executeWithoutResult(s -> {
                    jdbc.queryForObject("SELECT id FROM job_locks WHERE job_name = 'reconciliation' FOR UPDATE", Long.class);
                    held.countDown();
                    try { release.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
                });
            } catch (Throwable t) { err.set(t); }
        });
        holder.start();
        try {
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(job.run()).isEmpty();
            Res api = post("/admin/reconciliation/run", Map.of());
            assertThat(api.status()).isEqualTo(409);
            assertThat(api.body().get("code").asText()).isEqualTo("RECONCILIATION_RUNNING");
        } finally {
            release.countDown();
            holder.join();
        }
        assertThat(err.get()).isNull();
        assertThat(job.run()).isPresent();
    }

    private static boolean disjoint(Map<String, Object> a, Map<String, Object> b) {
        Set<Object> x = Set.of(a.get("from_account_id"), a.get("to_account_id"));
        return !x.contains(b.get("from_account_id")) && !x.contains(b.get("to_account_id"));
    }

    private static Set<String> toSet(Res report, boolean rootCausesOnly) {
        Set<String> out = new java.util.HashSet<>();
        report.body().get("issues").forEach(i -> {
            if (!rootCausesOnly || i.get("caused_by_transfer_id").isNull()) {
                out.add(i.get("check_name").asText() + ":" + (i.get("entity_id").isNull() ? "null" : i.get("entity_id").asText()));
            }
        });
        return out;
    }

    private void asSuperuser(String... sql) {
        jdbc.execute((ConnectionCallback<Void>) c -> {
            try (Statement st = c.createStatement()) {
                st.execute("SET session_replication_role = replica");
                try {
                    for (String s : sql) st.execute(s);
                } finally {
                    st.execute("SET session_replication_role = DEFAULT");
                }
            }
            return null;
        });
    }
}
