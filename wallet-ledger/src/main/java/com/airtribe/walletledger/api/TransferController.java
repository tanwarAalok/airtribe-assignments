package com.airtribe.walletledger.api;

import com.airtribe.walletledger.idempotency.Idempotency;
import com.airtribe.walletledger.idempotency.Idempotency.Reply;
import com.airtribe.walletledger.ledger.TransferService;
import com.airtribe.walletledger.web.ApiException;
import com.airtribe.walletledger.web.Bodies;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/transfers")
public class TransferController {
    record WalletMove(Long walletId, Long amount, String note) {}
    record PeerMove(Long fromWalletId, Long toWalletId, Long amount, String note) {}

    private final JdbcTemplate jdbc;
    private final Idempotency idempotency;
    private final Bodies bodies;
    private final TransferService transfers;

    public TransferController(JdbcTemplate jdbc, Idempotency idempotency, Bodies bodies, TransferService transfers) {
        this.jdbc = jdbc;
        this.idempotency = idempotency;
        this.bodies = bodies;
        this.transfers = transfers;
    }

    @PostMapping("/topup")
    ResponseEntity<String> topup(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                 @RequestBody(required = false) String body, HttpServletRequest req) {
        WalletMove in = bodies.read(body, WalletMove.class);
        long owner = walletOwner(Bodies.require(in.walletId(), "wallet_id"));
        return idempotency.run(owner, key, req.getMethod(), req.getRequestURI(), body, "user:" + owner,
                () -> created(transfers.topup(in.walletId(), Bodies.requirePositive(in.amount()), in.note())));
    }

    @PostMapping
    ResponseEntity<String> peer(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                @RequestBody(required = false) String body, HttpServletRequest req) {
        PeerMove in = bodies.read(body, PeerMove.class);
        long owner = walletOwner(Bodies.require(in.fromWalletId(), "from_wallet_id"));
        Bodies.require(in.toWalletId(), "to_wallet_id");
        return idempotency.run(owner, key, req.getMethod(), req.getRequestURI(), body, "user:" + owner,
                () -> created(transfers.peer(in.fromWalletId(), in.toWalletId(), Bodies.requirePositive(in.amount()), in.note())));
    }

    @PostMapping("/withdraw")
    ResponseEntity<String> withdraw(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                    @RequestBody(required = false) String body, HttpServletRequest req) {
        WalletMove in = bodies.read(body, WalletMove.class);
        long owner = walletOwner(Bodies.require(in.walletId(), "wallet_id"));
        return idempotency.run(owner, key, req.getMethod(), req.getRequestURI(), body, "user:" + owner,
                () -> created(transfers.withdraw(in.walletId(), Bodies.requirePositive(in.amount()), in.note())));
    }

    // Reversal is an operator action, so its key is not scoped to a user (user_id NULL).
    @PostMapping("/{id}/reverse")
    ResponseEntity<String> reverse(@PathVariable long id, @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                   @RequestBody(required = false) String body, HttpServletRequest req) {
        return idempotency.run(null, key, req.getMethod(), req.getRequestURI(), body, "admin",
                () -> new Reply(201, transfers.reverse(id)));
    }

    @GetMapping("/{id}")
    Map<String, Object> get(@PathVariable long id) {
        List<Map<String, Object>> t = jdbc.queryForList(
                "SELECT id, type, status, amount, from_account_id, to_account_id, reverses_transfer_id, note, created_at "
                        + "FROM transfers WHERE id = ?", id);
        if (t.isEmpty()) throw ApiException.notFound("transfer " + id);
        Map<String, Object> out = new java.util.LinkedHashMap<>(t.get(0));
        out.put("entries", jdbc.queryForList(
                "SELECT id, account_id, direction, amount, created_at FROM ledger_entries WHERE transfer_id = ? ORDER BY id", id));
        out.put("status_history", jdbc.queryForList(
                "SELECT from_status, to_status, changed_by, changed_at FROM transfer_status_history WHERE transfer_id = ? ORDER BY id", id));
        out.put("risk_flags", jdbc.queryForList(
                "SELECT r.code AS rule, f.action, f.detail, f.label, f.explanation FROM risk_flags f "
                        + "JOIN risk_rules r ON r.id = f.rule_id WHERE f.transfer_id = ? ORDER BY f.id", id));
        return out;
    }

    private static Reply created(TransferService.Result r) {
        return new Reply("HELD".equals(r.status()) ? 202 : 201, r);
    }

    private long walletOwner(long walletId) {
        List<Long> owner = jdbc.queryForList("SELECT user_id FROM accounts WHERE id = ? AND kind = 'USER_WALLET'", Long.class, walletId);
        if (owner.isEmpty()) throw ApiException.notFound("wallet " + walletId);
        return owner.get(0);
    }
}
