package com.platform1.discount.budget;

import java.math.BigDecimal;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Option A: conditional SQL updates. The check and the decrement are ONE statement
 * ({@code ... WHERE budget_remaining >= :amt}), so PostgreSQL evaluates the condition against the latest
 * committed row under its row lock; two concurrent requests cannot both see "1.00 left" and both spend it.
 * The affected-row count tells us whether we won.
 *
 * <p>Lock order is always user-spend row, then campaign row, in every transaction, so two redemptions can
 * never wait on each other in a cycle (no deadlocks). Cost: every redemption of a campaign serializes on
 * that campaign's row until commit, which caps throughput per hot campaign (measured in Phase 5, S14).
 */
@Component
public class SqlBudgetLedger implements BudgetLedger {

    private static final String SPEND_USER_CAP = """
            INSERT INTO user_campaign_spend (user_id, campaign_id, spent)
            VALUES (:userId, :campaignId, :amount)
            ON CONFLICT (user_id, campaign_id) DO UPDATE
               SET spent = user_campaign_spend.spent + EXCLUDED.spent
             WHERE user_campaign_spend.spent + EXCLUDED.spent <= :cap
            """;

    private static final String SPEND_BUDGET = """
            UPDATE campaigns
               SET budget_remaining = budget_remaining - :amount
             WHERE campaign_id = :campaignId
               AND status = 'ACTIVE'
               AND budget_remaining >= :amount
            """;

    private final JdbcClient jdbc;

    public SqlBudgetLedger(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String name() {
        return "sql";
    }

    @Override
    public boolean transactional() {
        return true;
    }

    /**
     * Overridden only to carry {@code @Transactional}: the interface's default method would call the four-argument
     * one on {@code this}, which bypasses Spring's proxy, and a rejected spend's user-cap increment would then commit
     * (the contract test caught exactly that).
     */
    @Override
    @Transactional
    public long reserve(String campaignId, String userId, BigDecimal amount) {
        return reserve(campaignId, userId, amount, null);
    }

    @Override
    @Transactional
    public void release(String campaignId, String userId, BigDecimal amount, long token) {
        release(campaignId, userId, amount, token, null);
    }

    @Override
    @Transactional
    public long reserve(String campaignId, String userId, BigDecimal amount, String reservationId) {
        BigDecimal amt = Money.requirePositiveCents(amount);
        CampaignLimits limits = limits(campaignId)
                .orElseThrow(() -> new BudgetRejectedException(RejectionReason.CAMPAIGN_NOT_FOUND));
        if (!"ACTIVE".equals(limits.status())) {
            throw new BudgetRejectedException(RejectionReason.CAMPAIGN_NOT_ACTIVE);
        }
        // The first insert for a user also needs the cap check (the ON CONFLICT WHERE only guards updates).
        if (amt.compareTo(limits.perUserCap()) > 0) {
            throw new BudgetRejectedException(RejectionReason.USER_CAP_EXCEEDED);
        }
        int capRows = jdbc.sql(SPEND_USER_CAP)
                .param("userId", userId).param("campaignId", campaignId)
                .param("amount", amt).param("cap", limits.perUserCap())
                .update();
        if (capRows == 0) {
            throw new BudgetRejectedException(RejectionReason.USER_CAP_EXCEEDED);
        }
        int budgetRows = jdbc.sql(SPEND_BUDGET).param("campaignId", campaignId).param("amount", amt).update();
        if (budgetRows == 0) {
            // Rolls back the user-cap increment above. Re-read to tell "paused meanwhile" from "ran out".
            throw new BudgetRejectedException(limits(campaignId)
                    .filter(l -> !"ACTIVE".equals(l.status()))
                    .map(l -> RejectionReason.CAMPAIGN_NOT_ACTIVE)
                    .orElse(RejectionReason.INSUFFICIENT_BUDGET));
        }
        return 0;
    }

    @Override
    @Transactional
    public void release(String campaignId, String userId, BigDecimal amount, long token, String reservationId) {
        // Not needed by the SQL path (a failed transaction rolls back), kept for interface symmetry and for
        // operational refunds.
        BigDecimal amt = Money.requirePositiveCents(amount);
        jdbc.sql("UPDATE campaigns SET budget_remaining = budget_remaining + :amount WHERE campaign_id = :campaignId")
                .param("amount", amt).param("campaignId", campaignId).update();
        jdbc.sql("UPDATE user_campaign_spend SET spent = spent - :amount "
                        + "WHERE user_id = :userId AND campaign_id = :campaignId AND spent >= :amount")
                .param("amount", amt).param("userId", userId).param("campaignId", campaignId).update();
    }

    @Override
    public BigDecimal remaining(String campaignId) {
        return jdbc.sql("SELECT budget_remaining FROM campaigns WHERE campaign_id = :id").param("id", campaignId)
                .query(BigDecimal.class).optional().orElse(BigDecimal.ZERO);
    }

    private Optional<CampaignLimits> limits(String campaignId) {
        return jdbc.sql("SELECT status, per_user_cap FROM campaigns WHERE campaign_id = :id")
                .param("id", campaignId)
                .query((rs, i) -> new CampaignLimits(rs.getString("status"), rs.getBigDecimal("per_user_cap")))
                .optional();
    }

    private record CampaignLimits(String status, BigDecimal perUserCap) {}
}
