package com.airtribe.walletledger.api;

import com.airtribe.walletledger.ai.StatementQa;
import com.airtribe.walletledger.idempotency.Idempotency;
import com.airtribe.walletledger.idempotency.Idempotency.Reply;
import com.airtribe.walletledger.web.ApiException;
import com.airtribe.walletledger.web.Bodies;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Set;

@RestController
public class UserController {
    record CreateUser(String name, String email, String phone, String kycStatus) {}
    record User(long id, String name, String email, String phone, String kycStatus) {}
    record CreateWallet(String name) {}
    record Wallet(long id, long userId, String name, String currency, long balance) {}
    record Balance(long walletId, long balance, String currency) {}
    record Entry(long entryId, long transferId, String transferType, String direction, long amount,
                 OffsetDateTime createdAt, String note) {}
    record Statement(long walletId, List<Entry> entries, String nextCursor) {}
    record Ask(String question) {}

    private final JdbcTemplate jdbc;
    private final Idempotency idempotency;
    private final Bodies bodies;
    private final StatementQa qa;

    public UserController(JdbcTemplate jdbc, Idempotency idempotency, Bodies bodies, StatementQa qa) {
        this.jdbc = jdbc;
        this.idempotency = idempotency;
        this.bodies = bodies;
        this.qa = qa;
    }

    @PostMapping("/users")
    ResponseEntity<String> createUser(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                      @RequestBody(required = false) String body, HttpServletRequest req) {
        return idempotency.run(null, key, req.getMethod(), req.getRequestURI(), body, "api", () -> {
            CreateUser in = bodies.read(body, CreateUser.class);
            String kyc = in.kycStatus() == null ? "PENDING" : in.kycStatus();
            if (!Set.of("PENDING", "VERIFIED", "REJECTED").contains(kyc)) throw ApiException.badRequest("kyc_status must be PENDING, VERIFIED or REJECTED");
            String email = Bodies.require(in.email(), "email").trim().toLowerCase();
            if (!email.contains("@")) throw ApiException.badRequest("email is invalid");
            try {
                Long id = jdbc.queryForObject("INSERT INTO users (name, email, phone, kyc_status) VALUES (?, ?, ?, ?) RETURNING id",
                        Long.class, Bodies.require(in.name(), "name").trim(), email, Bodies.require(in.phone(), "phone").trim(), kyc);
                return new Reply(201, new User(id, in.name().trim(), email, in.phone().trim(), kyc));
            } catch (DuplicateKeyException e) {
                throw ApiException.conflict("DUPLICATE_USER", "a user with this email or phone already exists");
            }
        });
    }

    @PostMapping("/users/{id}/wallets")
    ResponseEntity<String> openWallet(@PathVariable long id, @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                      @RequestBody(required = false) String body, HttpServletRequest req) {
        requireUser(id);
        return idempotency.run(id, key, req.getMethod(), req.getRequestURI(), body, "user:" + id, () -> {
            CreateWallet in = bodies.read(body, CreateWallet.class);
            String name = in.name() == null || in.name().isBlank() ? "Main" : in.name().trim();
            Long walletId = jdbc.queryForObject("INSERT INTO accounts (user_id, kind, name) VALUES (?, 'USER_WALLET', ?) RETURNING id",
                    Long.class, id, name);
            return new Reply(201, new Wallet(walletId, id, name, "INR", 0));
        });
    }

    @GetMapping("/wallets/{id}/balance")
    Balance balance(@PathVariable long id) {
        List<Balance> rows = jdbc.query("SELECT id, balance, currency FROM accounts WHERE id = ? AND kind = 'USER_WALLET'",
                (rs, i) -> new Balance(rs.getLong(1), rs.getLong(2), rs.getString(3)), id);
        if (rows.isEmpty()) throw ApiException.notFound("wallet " + id);
        return rows.get(0);
    }

    /**
     * Newest first. Two modes:
     *  - ?limit=&offset=  (OFFSET: Postgres still reads and throws away `offset` rows, slow on deep pages)
     *  - ?limit=&cursor=  (keyset on (created_at, id): an index seek, same cost on every page)
     */
    @GetMapping("/wallets/{id}/statement")
    Statement statement(@PathVariable long id, @RequestParam(defaultValue = "50") int limit,
                        @RequestParam(defaultValue = "0") int offset, @RequestParam(required = false) String cursor) {
        balance(id); // 404 if not a wallet
        if (limit < 1 || limit > 500) throw ApiException.badRequest("limit must be 1..500");
        if (offset < 0) throw ApiException.badRequest("offset must be >= 0");
        String select = "SELECT e.id, e.transfer_id, t.type, e.direction, e.amount, e.created_at, t.note "
                + "FROM ledger_entries e JOIN transfers t ON t.id = e.transfer_id WHERE e.account_id = ? ";
        String order = " ORDER BY e.created_at DESC, e.id DESC LIMIT ?";
        List<Entry> entries;
        if (cursor != null) {
            String[] c = decodeCursor(cursor);
            entries = jdbc.query(select + "AND (e.created_at, e.id) < (?::timestamptz, ?)" + order, this::entry,
                    id, c[0], Long.parseLong(c[1]), limit);
        } else {
            entries = jdbc.query(select + order + " OFFSET ?", this::entry, id, limit, offset);
        }
        String next = entries.size() < limit ? null : encodeCursor(entries.get(entries.size() - 1));
        return new Statement(id, entries, next);
    }

    @PostMapping("/users/{id}/statement/ask")
    ResponseEntity<String> ask(@PathVariable long id, @RequestHeader(value = "Idempotency-Key", required = false) String key,
                               @RequestBody(required = false) String body, HttpServletRequest req) {
        requireUser(id);
        return idempotency.run(id, key, req.getMethod(), req.getRequestURI(), body, "user:" + id, () -> {
            Ask in = bodies.read(body, Ask.class);
            String q = Bodies.require(in.question(), "question");
            if (q.length() > 500) throw ApiException.badRequest("question is too long (max 500 chars)");
            return new Reply(200, qa.answer(id, q));
        });
    }

    private Entry entry(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Entry(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                rs.getObject(6, OffsetDateTime.class), rs.getString(7));
    }

    private static String encodeCursor(Entry last) {
        String raw = last.createdAt() + "|" + last.entryId();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String[] decodeCursor(String cursor) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
            OffsetDateTime.parse(parts[0]);
            Long.parseLong(parts[1]);
            return parts;
        } catch (RuntimeException e) {
            throw ApiException.badRequest("invalid cursor");
        }
    }

    private void requireUser(long id) {
        if (!jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM users WHERE id = ?)", Boolean.class, id)) {
            throw ApiException.notFound("user " + id);
        }
    }
}
