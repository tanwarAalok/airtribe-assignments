package com.airtribe.walletledger.ledger;

import com.airtribe.walletledger.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * The money path. Every method runs INSIDE the caller's transaction (opened by Idempotency.run,
 * READ COMMITTED). Correctness comes from row locks, not the isolation level:
 *   1. lock both account rows with SELECT ... FOR UPDATE, always in ascending id order (no deadlocks);
 *   2. re-read the balance while holding the lock and reject if it is short;
 *   3. insert the transfer + balanced ledger entries and update stored balances;
 *   4. the caller commits; any exception before that rolls everything back.
 */
@Service
public class TransferService {
    public record Account(long id, String kind, Long userId, long balance) {
        boolean isWallet() { return "USER_WALLET".equals(kind); }
    }

    public record Result(long transferId, String status, List<String> flags) {}

    private final JdbcTemplate jdbc;
    private final RiskRules risk;

    public TransferService(JdbcTemplate jdbc, RiskRules risk) {
        this.jdbc = jdbc;
        this.risk = risk;
    }

    public Result topup(long walletId, long amount, String note) {
        return move("TOPUP", systemAccount("SYSTEM_CASH_IN"), walletId, amount, note, false);
    }

    public Result withdraw(long walletId, long amount, String note) {
        return move("WITHDRAWAL", walletId, systemAccount("SYSTEM_CASH_OUT"), amount, note, false);
    }

    public Result peer(long fromWalletId, long toWalletId, long amount, String note) {
        if (fromWalletId == toWalletId) throw ApiException.unprocessable("SAME_ACCOUNT", "cannot transfer to the same wallet");
        return move("PEER", fromWalletId, toWalletId, amount, note, true);
    }

    private Result move(String type, long fromId, long toId, long amount, String note, boolean checkRisk) {
        if (amount <= 0) throw ApiException.unprocessable("INVALID_AMOUNT", "amount must be a positive number of paise");
        Account[] locked = lockInOrder(fromId, toId);
        Account from = locked[0].id() == fromId ? locked[0] : locked[1];
        Account to = locked[0].id() == toId ? locked[0] : locked[1];
        if ("PEER".equals(type) && !(from.isWallet() && to.isWallet())) {
            throw ApiException.unprocessable("INVALID_ACCOUNT", "peer transfers are wallet to wallet");
        }
        if (!"PEER".equals(type) && !(from.isWallet() || to.isWallet())) {
            throw ApiException.unprocessable("INVALID_ACCOUNT", "account is not a user wallet");
        }

        // Balance first: a transfer that can't be paid is rejected outright, never queued for review.
        // (Release re-checks it, since the balance can change while a transfer is held.)
        if (from.isWallet() && from.balance() < amount) {
            throw ApiException.unprocessable("INSUFFICIENT_FUNDS", "wallet " + fromId + " has insufficient funds");
        }

        List<RiskRules.Hit> hits = checkRisk ? risk.evaluate(fromId, toId, amount) : List.of();
        List<String> flags = hits.stream().map(RiskRules.Hit::code).toList();
        if (hits.stream().anyMatch(h -> "HOLD".equals(h.action()))) {
            // Held: record the transfer and its flags, move no money until an admin releases it.
            Long transferId = jdbc.queryForObject(
                    "INSERT INTO transfers (type, status, amount, from_account_id, to_account_id, note) "
                            + "VALUES (?, 'HELD', ?, ?, ?, ?) RETURNING id",
                    Long.class, type, amount, fromId, toId, note);
            saveFlags(transferId, hits);
            return new Result(transferId, "HELD", flags);
        }

        Long transferId = jdbc.queryForObject(
                "INSERT INTO transfers (type, status, amount, from_account_id, to_account_id, note) "
                        + "VALUES (?, 'POSTED', ?, ?, ?, ?) RETURNING id",
                Long.class, type, amount, fromId, toId, note);
        post(transferId, fromId, toId, amount);
        saveFlags(transferId, hits); // FLAG-only rules: allowed, but recorded
        return new Result(transferId, "POSTED", flags);
    }

    /** Reversal: a NEW transfer pointing at the original, moving the money back. Entries are never edited. */
    public Result reverse(long originalId) {
        Original o = lockTransfer(originalId);
        if (!"POSTED".equals(o.status) || "REVERSAL".equals(o.type)) {
            throw ApiException.conflict("NOT_REVERSIBLE", "transfer " + originalId + " is " + o.status
                    + ("REVERSAL".equals(o.type) ? " (a reversal)" : "") + " and cannot be reversed");
        }
        Account[] locked = lockInOrder(o.fromId, o.toId);
        Account payer = locked[0].id() == o.toId ? locked[0] : locked[1]; // the original recipient pays it back
        if (payer.isWallet() && payer.balance() < o.amount) {
            throw ApiException.unprocessable("INSUFFICIENT_FUNDS", "wallet " + o.toId + " no longer has the funds to reverse");
        }
        Long reversalId = jdbc.queryForObject(
                "INSERT INTO transfers (type, status, amount, from_account_id, to_account_id, reverses_transfer_id, note) "
                        + "VALUES ('REVERSAL', 'POSTED', ?, ?, ?, ?, ?) RETURNING id",
                Long.class, o.amount, o.toId, o.fromId, originalId, "reversal of transfer " + originalId);
        post(reversalId, o.toId, o.fromId, o.amount);
        jdbc.update("UPDATE transfers SET status = 'REVERSED' WHERE id = ?", originalId);
        return new Result(reversalId, "POSTED", List.of());
    }

    /** Admin releases a held transfer: same lock-check-post sequence as a normal transfer. */
    public Result release(long transferId) {
        Original o = requireHeld(transferId);
        Account[] locked = lockInOrder(o.fromId, o.toId);
        Account from = locked[0].id() == o.fromId ? locked[0] : locked[1];
        if (from.isWallet() && from.balance() < o.amount) {
            throw ApiException.unprocessable("INSUFFICIENT_FUNDS", "wallet " + o.fromId + " has insufficient funds");
        }
        post(transferId, o.fromId, o.toId, o.amount);
        jdbc.update("UPDATE transfers SET status = 'POSTED' WHERE id = ?", transferId);
        return new Result(transferId, "POSTED", List.of());
    }

    /** Admin rejects a held transfer. No money ever moved, so there is nothing to undo in the ledger. */
    public Result cancel(long transferId) {
        requireHeld(transferId);
        jdbc.update("UPDATE transfers SET status = 'CANCELLED' WHERE id = ?", transferId);
        return new Result(transferId, "CANCELLED", List.of());
    }

    private record Original(String type, String status, long amount, long fromId, long toId) {}

    private Original lockTransfer(long id) {
        List<Original> rows = jdbc.query(
                "SELECT type, status, amount, from_account_id, to_account_id FROM transfers WHERE id = ? FOR UPDATE",
                (rs, i) -> new Original(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)), id);
        if (rows.isEmpty()) throw ApiException.notFound("transfer " + id);
        return rows.get(0);
    }

    private Original requireHeld(long id) {
        Original o = lockTransfer(id);
        if (!"HELD".equals(o.status)) throw ApiException.conflict("NOT_HELD", "transfer " + id + " is " + o.status + ", not HELD");
        return o;
    }

    private void saveFlags(long transferId, List<RiskRules.Hit> hits) {
        for (RiskRules.Hit h : hits) {
            jdbc.update("INSERT INTO risk_flags (transfer_id, rule_id, action, detail) VALUES (?, ?, ?, ?)",
                    transferId, h.ruleId(), h.action(), h.detail());
        }
    }

    /** Writes the debit + credit for one transfer and moves the stored balances. Caller holds the row locks. */
    void post(long transferId, long fromId, long toId, long amount) {
        jdbc.update("INSERT INTO ledger_entries (transfer_id, account_id, direction, amount) VALUES (?, ?, 'DEBIT', ?), (?, ?, 'CREDIT', ?)",
                transferId, fromId, amount, transferId, toId, amount);
        jdbc.update("UPDATE accounts SET balance = balance - ? WHERE id = ?", amount, fromId);
        jdbc.update("UPDATE accounts SET balance = balance + ? WHERE id = ?", amount, toId);
    }

    /** SELECT ... FOR UPDATE one row at a time, lowest id first, so two transfers never wait on each other in a cycle. */
    Account[] lockInOrder(long a, long b) {
        long first = Math.min(a, b), second = Math.max(a, b);
        return new Account[]{lock(first), lock(second)};
    }

    private Account lock(long id) {
        List<Account> rows = jdbc.query("SELECT id, kind, user_id, balance FROM accounts WHERE id = ? FOR UPDATE",
                (rs, i) -> new Account(rs.getLong("id"), rs.getString("kind"), (Long) rs.getObject("user_id"), rs.getLong("balance")),
                id);
        if (rows.isEmpty()) throw ApiException.notFound("account " + id);
        return rows.get(0);
    }

    // ponytail: every top-up/withdrawal locks the one cash-in/cash-out row, so they serialize globally;
    // shard system accounts (N cash-in rows, pick one by hash) if that becomes the bottleneck.
    private long systemAccount(String kind) {
        return jdbc.queryForObject("SELECT id FROM accounts WHERE kind = ? AND user_id IS NULL", Long.class, kind);
    }
}
