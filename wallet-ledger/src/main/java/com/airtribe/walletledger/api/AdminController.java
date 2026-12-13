package com.airtribe.walletledger.api;

import com.airtribe.walletledger.idempotency.Idempotency;
import com.airtribe.walletledger.idempotency.Idempotency.Reply;
import com.airtribe.walletledger.ledger.TransferService;
import com.airtribe.walletledger.recon.ReconciliationJob;
import com.airtribe.walletledger.web.ApiException;
import com.airtribe.walletledger.web.Bodies;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Operator endpoints. No auth in this project (see README: assumptions). */
@RestController
@RequestMapping("/admin")
public class AdminController {
    record Decision(String decision) {}

    private final JdbcTemplate jdbc;
    private final Idempotency idempotency;
    private final Bodies bodies;
    private final TransferService transfers;
    private final ReconciliationJob reconciliation;

    public AdminController(JdbcTemplate jdbc, Idempotency idempotency, Bodies bodies, TransferService transfers,
                           ReconciliationJob reconciliation) {
        this.jdbc = jdbc;
        this.idempotency = idempotency;
        this.bodies = bodies;
        this.transfers = transfers;
        this.reconciliation = reconciliation;
    }

    // ponytail: runs synchronously and answers 202 with the finished run; move to a queue if a run gets slow.
    @PostMapping("/reconciliation/run")
    ResponseEntity<String> runReconciliation(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                             @RequestBody(required = false) String body, HttpServletRequest req) {
        return idempotency.run(null, key, req.getMethod(), req.getRequestURI(), body, "admin",
                () -> new Reply(202, reconciliation.run().orElseThrow(() ->
                        ApiException.conflict("RECONCILIATION_RUNNING", "another reconciliation run is in progress"))));
    }

    @GetMapping("/reconciliation/runs/{id}")
    Map<String, Object> run(@PathVariable long id) {
        List<Map<String, Object>> run = jdbc.queryForList("SELECT * FROM reconciliation_runs WHERE id = ?", id);
        if (run.isEmpty()) throw ApiException.notFound("reconciliation run " + id);
        Map<String, Object> out = new LinkedHashMap<>(run.get(0));
        out.put("issues", jdbc.queryForList("SELECT check_name, entity_id, expected, actual, caused_by_transfer_id "
                + "FROM reconciliation_issues WHERE run_id = ? ORDER BY id", id));
        return out;
    }

    @GetMapping("/risk/queue")
    List<Map<String, Object>> riskQueue() {
        return jdbc.queryForList("SELECT t.id AS transfer_id, t.status, t.type, t.amount, t.from_account_id, t.to_account_id, "
                + "t.created_at, r.code AS rule, f.action, f.detail, f.label, f.explanation "
                + "FROM risk_flags f JOIN transfers t ON t.id = f.transfer_id JOIN risk_rules r ON r.id = f.rule_id "
                + "ORDER BY (t.status = 'HELD') DESC, t.created_at DESC, f.id LIMIT 200");
    }

    @PostMapping("/risk/{transferId}/decision")
    ResponseEntity<String> decide(@PathVariable long transferId, @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                  @RequestBody(required = false) String body, HttpServletRequest req) {
        return idempotency.run(null, key, req.getMethod(), req.getRequestURI(), body, "admin", () -> {
            String decision = Bodies.require(bodies.read(body, Decision.class).decision(), "decision");
            return switch (decision) {
                case "RELEASE" -> new Reply(200, transfers.release(transferId));
                case "REVERSE" -> new Reply(200, transfers.cancel(transferId));
                default -> throw ApiException.badRequest("decision must be RELEASE or REVERSE");
            };
        });
    }
}
