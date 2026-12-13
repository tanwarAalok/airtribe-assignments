package com.airtribe.walletledger;

import com.airtribe.walletledger.ai.FlagExplainer;
import com.airtribe.walletledger.recon.ReconciliationJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Only active in the worker container (app.worker.enabled=true). */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "app.worker.enabled", havingValue = "true")
public class NightlyJobs {
    private static final Logger log = LoggerFactory.getLogger(NightlyJobs.class);

    private final ReconciliationJob reconciliation;
    private final FlagExplainer explainer;
    private final JdbcTemplate jdbc;

    public NightlyJobs(ReconciliationJob reconciliation, FlagExplainer explainer, JdbcTemplate jdbc) {
        this.reconciliation = reconciliation;
        this.explainer = explainer;
        this.jdbc = jdbc;
    }

    @Scheduled(cron = "${app.nightly-cron}")
    public void nightly() {
        reconciliation.run().ifPresentOrElse(
                r -> log.info("reconciliation run {}: {} ({} problems, {} issues)", r.runId(), r.status(), r.problemCount(), r.issueCount()),
                () -> log.info("reconciliation already running elsewhere, skipped"));
        log.info("explained {} risk flags", explainer.explainToday());
        int purged = jdbc.update("DELETE FROM idempotency_keys WHERE created_at < now() - interval '24 hours'");
        log.info("purged {} idempotency keys older than 24h", purged);
    }
}
