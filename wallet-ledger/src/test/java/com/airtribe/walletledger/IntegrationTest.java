package com.airtribe.walletledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/** Real Postgres (Testcontainers, shared by all test classes) + the real HTTP API on a random port. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class IntegrationTest {
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        PG.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("ANTHROPIC_API_KEY", () -> ""); // always the offline mock in tests
    }

    @LocalServerPort
    int port;
    @Autowired
    protected JdbcTemplate jdbc;

    protected static final ObjectMapper JSON = new ObjectMapper();
    protected static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    public record Res(int status, JsonNode body, String raw) {}

    protected Res post(String path, Object body, String key) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : JSON.writeValueAsString(body)));
            if (key != null) b.header("Idempotency-Key", key);
            return send(b.build());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    protected Res post(String path, Object body) {
        return post(path, body, UUID.randomUUID().toString());
    }

    protected Res get(String path) {
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build());
    }

    private Res send(HttpRequest req) {
        try {
            HttpResponse<String> r = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            return new Res(r.statusCode(), r.body().isEmpty() ? null : JSON.readTree(r.body()), r.body());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    protected long createUser(String name) {
        String u = UUID.randomUUID().toString();
        Res r = post("/users", Map.of("name", name, "email", u + "@example.test", "phone", u));
        if (r.status() != 201) throw new AssertionError("create user: " + r.raw());
        return r.body().get("id").asLong();
    }

    protected long openWallet(long userId) {
        Res r = post("/users/" + userId + "/wallets", Map.of("name", "Main"));
        if (r.status() != 201) throw new AssertionError("open wallet: " + r.raw());
        return r.body().get("id").asLong();
    }

    protected long topup(long walletId, long amount) {
        Res r = post("/transfers/topup", Map.of("wallet_id", walletId, "amount", amount));
        if (r.status() != 201) throw new AssertionError("topup: " + r.raw());
        return r.body().get("transfer_id").asLong();
    }

    protected long balance(long walletId) {
        return get("/wallets/" + walletId + "/balance").body().get("balance").asLong();
    }

    protected void setRulesEnabled(boolean enabled) {
        jdbc.update("UPDATE risk_rules SET enabled = ?", enabled);
    }

    protected void loadSeedFunction() throws Exception {
        jdbc.execute(Files.readString(Path.of("scripts/seed.sql")));
    }
}
