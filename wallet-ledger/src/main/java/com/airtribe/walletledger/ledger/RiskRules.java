package com.airtribe.walletledger.ledger;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Fraud rules. Each is one query that runs inside the transfer transaction, AFTER the sender's row is
 * locked (so concurrent transfers from one wallet see each other's rows). Thresholds come from risk_rules.
 */
@Component
public class RiskRules {
    public record Hit(long ruleId, String code, String action, String detail) {}

    private final JdbcTemplate jdbc;

    public RiskRules(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Hit> evaluate(long fromId, long toId, long amount) {
        List<Hit> hits = new ArrayList<>();
        jdbc.query("SELECT id, code, action, max_count, window_minutes, multiplier, lookback_days, min_amount "
                + "FROM risk_rules WHERE enabled ORDER BY id", rs -> {
            long id = rs.getLong("id");
            String code = rs.getString("code"), action = rs.getString("action");
            String detail = switch (code) {
                case "VELOCITY" -> velocity(fromId, rs.getInt("max_count"), rs.getInt("window_minutes"));
                case "AMOUNT_SPIKE" -> spike(fromId, amount, rs.getBigDecimal("multiplier"), rs.getInt("lookback_days"));
                case "NEW_PAYEE_LARGE" -> newPayee(fromId, toId, amount, rs.getLong("min_amount"));
                default -> null;
            };
            if (detail != null) hits.add(new Hit(id, code, action, detail));
        });
        return hits;
    }

    // index: transfers_from_created_idx (from_account_id, created_at)
    private String velocity(long fromId, int maxCount, int windowMinutes) {
        Integer recent = jdbc.queryForObject(
                "SELECT count(*) FROM transfers WHERE from_account_id = ? AND type = 'PEER' AND status <> 'CANCELLED' "
                        + "AND created_at > now() - make_interval(mins => ?)", Integer.class, fromId, windowMinutes);
        return recent >= maxCount
                ? "this would be outgoing transfer #" + (recent + 1) + " in " + windowMinutes + " minutes (limit " + maxCount + ")"
                : null;
    }

    // index: transfers_from_created_idx (from_account_id, created_at)
    private String spike(long fromId, long amount, BigDecimal multiplier, int lookbackDays) {
        BigDecimal avg = jdbc.queryForObject(
                "SELECT avg(amount) FROM transfers WHERE from_account_id = ? AND type = 'PEER' "
                        + "AND status IN ('POSTED', 'REVERSED') AND created_at > now() - make_interval(days => ?)",
                BigDecimal.class, fromId, lookbackDays);
        if (avg == null) return null; // no history, nothing to compare against
        return BigDecimal.valueOf(amount).compareTo(avg.multiply(multiplier)) > 0
                ? "amount " + amount + " is over " + multiplier + "x the " + lookbackDays + "-day average of " + avg.longValue()
                : null;
    }

    // index: transfers_from_to_idx (from_account_id, to_account_id)
    private String newPayee(long fromId, long toId, long amount, long minAmount) {
        if (amount <= minAmount) return null;
        Boolean paidBefore = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM transfers WHERE from_account_id = ? AND to_account_id = ? "
                        + "AND type = 'PEER' AND status IN ('POSTED', 'REVERSED'))", Boolean.class, fromId, toId);
        return paidBefore ? null : "first transfer to account " + toId + ", amount " + amount + " above " + minAmount;
    }
}
