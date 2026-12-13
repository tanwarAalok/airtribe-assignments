package com.airtribe.walletledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Milestone 5, part A: rules hold or flag transfers inside the transfer transaction. */
class RiskTest extends IntegrationTest {
    long asha, rahul;

    @BeforeEach
    void setUp() {
        asha = openWallet(createUser("Asha"));
        rahul = openWallet(createUser("Rahul"));
        topup(asha, 10_000_000); // Rs 1,00,000
    }

    private Res send(long amount) {
        return post("/transfers", Map.of("from_wallet_id", asha, "to_wallet_id", rahul, "amount", amount));
    }

    @Test
    void velocityHoldsTheSixthTransferAndMovesNoMoney() {
        for (int i = 0; i < 5; i++) assertThat(send(1_000).status()).isEqualTo(201);
        Res sixth = send(1_000);

        assertThat(sixth.status()).isEqualTo(202);
        assertThat(sixth.body().get("status").asText()).isEqualTo("HELD");
        assertThat(sixth.body().get("flags").toString()).contains("VELOCITY");
        assertThat(balance(asha)).isEqualTo(10_000_000 - 5_000);
        long held = sixth.body().get("transfer_id").asLong();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_entries WHERE transfer_id = ?", Long.class, held)).isZero();
        assertThat(get("/admin/risk/queue").raw()).contains("\"transfer_id\":" + held);

        Res released = post("/admin/risk/" + held + "/decision", Map.of("decision", "RELEASE"));
        assertThat(released.status()).isEqualTo(200);
        assertThat(balance(asha)).isEqualTo(10_000_000 - 6_000);
        assertThat(post("/admin/risk/" + held + "/decision", Map.of("decision", "RELEASE")).status()).isEqualTo(409);

        Res detail = get("/transfers/" + held);
        assertThat(detail.body().get("status").asText()).isEqualTo("POSTED");
        assertThat(detail.body().get("entries")).hasSize(2);
        // audit log: created HELD by the user, then POSTED by admin
        assertThat(detail.body().get("status_history").get(0).get("to_status").asText()).isEqualTo("HELD");
        assertThat(detail.body().get("status_history").get(0).get("changed_by").asText()).startsWith("user:");
        assertThat(detail.body().get("status_history").get(1).get("to_status").asText()).isEqualTo("POSTED");
        assertThat(detail.body().get("status_history").get(1).get("changed_by").asText()).isEqualTo("admin");
    }

    @Test
    void amountSpikeIsHeldAndCanBeRejected() {
        assertThat(send(1_000).status()).isEqualTo(201);
        assertThat(send(1_000).status()).isEqualTo(201);
        Res spike = send(5_001 + 100); // > 5x the Rs 10 average

        assertThat(spike.status()).isEqualTo(202);
        assertThat(spike.body().get("flags").toString()).contains("AMOUNT_SPIKE");
        long held = spike.body().get("transfer_id").asLong();
        Res rejected = post("/admin/risk/" + held + "/decision", Map.of("decision", "REVERSE"));
        assertThat(rejected.status()).isEqualTo(200);
        assertThat(get("/transfers/" + held).body().get("status").asText()).isEqualTo("CANCELLED");
        assertThat(balance(asha)).isEqualTo(10_000_000 - 2_000);
    }

    @Test
    void largeFirstPaymentToNewPayeeIsFlaggedButAllowed() {
        Res r = send(1_500_000); // Rs 15,000 to someone never paid before
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.body().get("status").asText()).isEqualTo("POSTED");
        assertThat(r.body().get("flags").toString()).contains("NEW_PAYEE_LARGE");
        assertThat(balance(rahul)).isEqualTo(1_500_000);

        // second large payment to the same payee: no longer new
        Res again = post("/transfers", Map.of("from_wallet_id", asha, "to_wallet_id", rahul, "amount", 1_400_000));
        assertThat(again.body().get("flags").toString()).doesNotContain("NEW_PAYEE_LARGE");
    }

    @Test
    void thresholdsComeFromTheTable() {
        jdbc.update("UPDATE risk_rules SET max_count = 1 WHERE code = 'VELOCITY'");
        try {
            assertThat(send(1_000).status()).isEqualTo(201);
            assertThat(send(1_000).status()).isEqualTo(202);
        } finally {
            jdbc.update("UPDATE risk_rules SET max_count = 5 WHERE code = 'VELOCITY'");
        }
    }

    @Test
    void reversalMovesMoneyBackOnceAndNeverEditsEntries() {
        long t = send(2_000).body().get("transfer_id").asLong();
        Res rev = post("/transfers/" + t + "/reverse", Map.of());
        assertThat(rev.status()).isEqualTo(201);
        assertThat(balance(asha)).isEqualTo(10_000_000);
        assertThat(balance(rahul)).isZero();
        assertThat(get("/transfers/" + t).body().get("status").asText()).isEqualTo("REVERSED");
        assertThat(get("/transfers/" + rev.body().get("transfer_id").asLong()).body().get("reverses_transfer_id").asLong()).isEqualTo(t);
        assertThat(post("/transfers/" + t + "/reverse", Map.of()).status()).isEqualTo(409);
    }

    @Test
    void ledgerEntriesCannotBeUpdatedOrDeleted() {
        long t = send(1_000).body().get("transfer_id").asLong();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                jdbc.update("UPDATE ledger_entries SET amount = 1 WHERE transfer_id = ?", t)).hasMessageContaining("append-only");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                jdbc.update("DELETE FROM ledger_entries WHERE transfer_id = ?", t)).hasMessageContaining("append-only");
    }
}
