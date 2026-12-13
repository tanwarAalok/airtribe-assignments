package com.airtribe.walletledger.idempotency;

import com.airtribe.walletledger.web.ApiErrors;
import com.airtribe.walletledger.web.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.airtribe.walletledger.ledger.Pg;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Runs a POST exactly once per (user, Idempotency-Key).
 *
 * One READ COMMITTED transaction: insert the key row FIRST, then run the work, then save the response
 * on the key row, then commit. The UNIQUE (user_id, key) constraint does the hard part: a concurrent
 * duplicate blocks on the unique index until the first commits, then fails and replays the saved response.
 */
@Component
public class Idempotency {
    public record Reply(int status, Object body) {}

    private static final class KeySeen extends RuntimeException {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public Idempotency(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
    }

    public ResponseEntity<String> run(Long userId, String keyHeader, String method, String path, String body,
                                      String actor, Supplier<Reply> work) {
        UUID key = parseKey(keyHeader);
        String hash = sha256(method + " " + path + "\n" + (body == null ? "" : body));
        try {
            return tx.execute(status -> {
                jdbc.queryForObject("SELECT set_config('app.actor', ?, true)", String.class, actor);
                // Wait at most 5s for a concurrent request holding the same key; then answer 409 "retry shortly".
                jdbc.execute("SET LOCAL lock_timeout = '5s'");
                try {
                    jdbc.update("INSERT INTO idempotency_keys (user_id, key, request_hash, status) "
                            + "VALUES (?, ?, ?, 'IN_PROGRESS')", userId, key, hash);
                } catch (DuplicateKeyException e) {
                    throw new KeySeen(); // rolls back; replayed below on a fresh connection
                }
                jdbc.execute("SET LOCAL lock_timeout = 0");

                Object savepoint = status.createSavepoint();
                Reply reply;
                try {
                    reply = work.get();
                } catch (ApiException e) {
                    // Business failure (e.g. INSUFFICIENT_FUNDS): undo the work but keep the key,
                    // so a retry gets this same answer instead of being re-evaluated.
                    status.rollbackToSavepoint(savepoint);
                    reply = new Reply(e.status, ApiErrors.body(e));
                }
                String responseBody = write(reply.body());
                jdbc.update("UPDATE idempotency_keys SET status = 'COMPLETED', response_code = ?, response_body = ? "
                        + "WHERE user_id IS NOT DISTINCT FROM ? AND key = ?", reply.status(), responseBody, userId, key);
                return respond(reply.status(), responseBody);
            });
        } catch (KeySeen e) {
            return replay(userId, key, hash);
        } catch (DataAccessException e) {
            if (!Pg.lockNotAvailable(e)) throw e;
            throw ApiException.conflict("IDEMPOTENCY_IN_PROGRESS", "a request with this key is still running; retry shortly");
        }
    }

    private ResponseEntity<String> replay(Long userId, UUID key, String hash) {
        List<ResponseEntity<String>> rows = jdbc.query(
                "SELECT request_hash, status, response_code, response_body FROM idempotency_keys "
                        + "WHERE user_id IS NOT DISTINCT FROM ? AND key = ?",
                (rs, i) -> {
                    if (!rs.getString("request_hash").equals(hash)) {
                        throw ApiException.unprocessable("IDEMPOTENCY_KEY_REUSED",
                                "this Idempotency-Key was used with a different request body");
                    }
                    if (!"COMPLETED".equals(rs.getString("status"))) return null;
                    return respond(rs.getInt("response_code"), rs.getString("response_body"));
                }, userId, key);
        if (rows.isEmpty() || rows.get(0) == null) {
            throw ApiException.conflict("IDEMPOTENCY_IN_PROGRESS", "a request with this key is still running; retry shortly");
        }
        return rows.get(0);
    }

    private static ResponseEntity<String> respond(int status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static UUID parseKey(String header) {
        if (header == null || header.isBlank()) throw ApiException.badRequest("Idempotency-Key header is required");
        try {
            return UUID.fromString(header.trim());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("Idempotency-Key must be a UUID");
        }
    }

    private String write(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
