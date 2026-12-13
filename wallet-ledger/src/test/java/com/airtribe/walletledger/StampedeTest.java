package com.airtribe.walletledger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Milestone 2 acceptance: Rs 500 in one wallet, 100 concurrent Rs 10 transfers out of it, 20 times in a row.
 * Fraud rules are switched off here: this test is about locking, and VELOCITY would (correctly) hold transfers 6+.
 */
class StampedeTest extends IntegrationTest {

    @BeforeEach
    void rulesOff() {
        setRulesEnabled(false);
    }

    @AfterEach
    void rulesOn() {
        setRulesEnabled(true);
    }

    @RepeatedTest(20)
    void hundredConcurrentTransfersFromOneWallet() throws Exception {
        long sender = openWallet(createUser("Asha"));
        long receiver = openWallet(createUser("Rahul"));
        topup(sender, 50_000); // Rs 500

        ExecutorService pool = Executors.newFixedThreadPool(100);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Res>> results = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return post("/transfers", Map.of("from_wallet_id", sender, "to_wallet_id", receiver, "amount", 1_000));
            }));
        }
        go.countDown();
        int ok = 0, insufficient = 0;
        for (Future<Res> f : results) {
            Res r = f.get(60, TimeUnit.SECONDS);
            if (r.status() == 201) ok++;
            else if (r.status() == 422 && "INSUFFICIENT_FUNDS".equals(r.body().get("code").asText())) insufficient++;
            else throw new AssertionError("unexpected response " + r.status() + " " + r.raw());
        }
        pool.shutdown();

        assertThat(ok).isEqualTo(50);
        assertThat(insufficient).isEqualTo(50);
        assertThat(balance(sender)).isZero();
        assertThat(balance(receiver)).isEqualTo(50_000);

        // computed from the ledger, not just the stored column
        Long computed = jdbc.queryForObject("SELECT COALESCE(SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE -amount END), 0) "
                + "FROM ledger_entries WHERE account_id = ?", Long.class, sender);
        assertThat(computed).isZero();
        Map<String, Object> totals = jdbc.queryForMap("SELECT "
                + "COALESCE(SUM(amount) FILTER (WHERE direction = 'DEBIT'), 0) AS debits, "
                + "COALESCE(SUM(amount) FILTER (WHERE direction = 'CREDIT'), 0) AS credits FROM ledger_entries");
        assertThat(totals.get("debits")).isEqualTo(totals.get("credits"));
        // never negative: the CHECK constraint guarantees it; also no wallet is negative right now
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts WHERE kind = 'USER_WALLET' AND balance < 0", Long.class)).isZero();
    }
}
