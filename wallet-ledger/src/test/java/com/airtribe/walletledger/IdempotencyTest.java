package com.airtribe.walletledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/** Milestone 3 acceptance. */
class IdempotencyTest extends IntegrationTest {
    long from, to;

    @BeforeEach
    void setUp() {
        from = openWallet(createUser("Asha"));
        to = openWallet(createUser("Rahul"));
        topup(from, 100_000);
    }

    private long transfersFrom(long wallet) {
        return jdbc.queryForObject("SELECT count(*) FROM transfers WHERE from_account_id = ?", Long.class, wallet);
    }

    @Test
    void sameRequestFiveTimesCreatesOneTransferAndFiveIdenticalResponses() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("from_wallet_id", from, "to_wallet_id", to, "amount", 2_500);
        List<Res> responses = new ArrayList<>();
        for (int i = 0; i < 5; i++) responses.add(post("/transfers", body, key));

        assertThat(responses).allSatisfy(r -> {
            assertThat(r.status()).isEqualTo(201);
            assertThat(r.raw()).isEqualTo(responses.get(0).raw());
        });
        assertThat(transfersFrom(from)).isEqualTo(1);
        assertThat(balance(from)).isEqualTo(97_500);
    }

    @Test
    void sameKeyTenTimesInParallelCreatesExactlyOneTransfer() throws Exception {
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("from_wallet_id", from, "to_wallet_id", to, "amount", 1_000);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Res>> fs = new ArrayList<>();
        for (int i = 0; i < 10; i++) fs.add(pool.submit(() -> { go.await(); return post("/transfers", body, key); }));
        go.countDown();
        List<Res> responses = new ArrayList<>();
        for (Future<Res> f : fs) responses.add(f.get(30, TimeUnit.SECONDS));
        pool.shutdown();

        assertThat(responses).allSatisfy(r -> {
            assertThat(r.status()).isEqualTo(201);
            assertThat(r.raw()).isEqualTo(responses.get(0).raw());
        });
        assertThat(transfersFrom(from)).isEqualTo(1);
        assertThat(balance(from)).isEqualTo(99_000);
    }

    @Test
    void sameKeyDifferentAmountIsRejectedAndMovesNoMoney() {
        String key = UUID.randomUUID().toString();
        assertThat(post("/transfers", Map.of("from_wallet_id", from, "to_wallet_id", to, "amount", 1_000), key).status()).isEqualTo(201);
        Res second = post("/transfers", Map.of("from_wallet_id", from, "to_wallet_id", to, "amount", 9_000), key);

        assertThat(second.status()).isEqualTo(422);
        assertThat(second.body().get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(second.body().has("request_id")).isTrue();
        assertThat(transfersFrom(from)).isEqualTo(1);
        assertThat(balance(from)).isEqualTo(99_000);
    }

    @Test
    void failedRequestReplaysTheSameFailure() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> tooMuch = Map.of("from_wallet_id", from, "to_wallet_id", to, "amount", 500_000);
        Res first = post("/transfers", tooMuch, key);
        topup(from, 1_000_000); // now it would succeed, but the key already has an answer
        Res retry = post("/transfers", tooMuch, key);

        assertThat(first.status()).isEqualTo(422);
        assertThat(retry.status()).isEqualTo(422);
        assertThat(retry.raw()).isEqualTo(first.raw());
        assertThat(transfersFrom(from)).isZero();
    }

    @Test
    void missingOrMalformedKeyIsA400() {
        Map<String, Object> body = Map.of("from_wallet_id", from, "to_wallet_id", to, "amount", 1_000);
        assertThat(post("/transfers", body, null).status()).isEqualTo(400);
        assertThat(post("/transfers", body, "not-a-uuid").status()).isEqualTo(400);
        assertThat(transfersFrom(from)).isZero();
    }

    @Test
    void amountsMustBeWholePaise() {
        assertThat(post("/transfers", "{\"from_wallet_id\":" + from + ",\"to_wallet_id\":" + to + ",\"amount\":10.5}").status()).isEqualTo(400);
        assertThat(post("/transfers", "{\"from_wallet_id\":" + from + ",\"to_wallet_id\":" + to + ",\"amount\":\"100\"}").status()).isEqualTo(400);
        assertThat(post("/transfers", Map.of("from_wallet_id", from, "to_wallet_id", to, "amount", -5)).status()).isEqualTo(422);
    }
}
