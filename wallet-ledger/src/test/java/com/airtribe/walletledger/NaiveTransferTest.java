package com.airtribe.walletledger;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Milestone 2, step 2 ("break it first"): read the balance, check it in code, write it back, with no lock.
 * This is NOT the app's code path; it exists to show the lost update that SELECT ... FOR UPDATE prevents.
 */
class NaiveTransferTest extends IntegrationTest {

    @Test
    void readCheckWriteWithoutLocksLosesUpdates() throws Exception {
        long sender = openWallet(createUser("Naive"));
        topup(sender, 50_000);

        AtomicInteger succeeded = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(100);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                long bal = jdbc.queryForObject("SELECT balance FROM accounts WHERE id = ?", Long.class, sender);
                if (bal < 1_000) return null;                       // "check in code"
                Thread.sleep(5);                                    // any real work between read and write
                jdbc.update("UPDATE accounts SET balance = ? WHERE id = ?", bal - 1_000, sender); // blind write
                succeeded.incrementAndGet();
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();

        long finalBalance = jdbc.queryForObject("SELECT balance FROM accounts WHERE id = ?", Long.class, sender);
        long actuallyDeducted = 50_000 - finalBalance;
        long shouldHaveDeducted = succeeded.get() * 1_000L;
        System.out.printf("NAIVE: %d transfers 'succeeded' (should be max 50), final balance %d paise, "
                + "deducted %d but should have deducted %d -> %d paise created from nothing%n",
                succeeded.get(), finalBalance, actuallyDeducted, shouldHaveDeducted, shouldHaveDeducted - actuallyDeducted);

        // put the stored balance back in line with the ledger so the other tests' books still balance
        jdbc.update("UPDATE accounts SET balance = 50000 WHERE id = ?", sender);

        assertThat(succeeded.get()).isGreaterThan(50);
        assertThat(actuallyDeducted).isLessThan(shouldHaveDeducted);
    }
}
