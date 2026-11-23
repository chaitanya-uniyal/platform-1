package com.platform1.discount.budget;

import java.math.BigDecimal;

/**
 * Spends from a campaign budget, enforcing the campaign total and the per-user cap atomically.
 * Two implementations (plan Phase 5): {@link SqlBudgetLedger} (Option A) and RedisBudgetLedger (Option B).
 */
public interface BudgetLedger {

    /**
     * Atomically checks and spends {@code amount}.
     *
     * @throws BudgetRejectedException if the spend is refused (nothing is spent)
     */
    void reserve(String campaignId, String userId, BigDecimal amount);

    /** Gives back a spend that was reserved but could not be recorded (compensation). */
    void release(String campaignId, String userId, BigDecimal amount);

    /** Current remaining budget as this ledger sees it (PostgreSQL for Option A, Redis for Option B). */
    BigDecimal remaining(String campaignId);

    String name();

    /**
     * True if {@link #reserve} joins the caller's database transaction (so a rollback undoes the spend). False means
     * the spend lives outside PostgreSQL and must be compensated with {@link #release} if the caller fails afterwards.
     */
    default boolean transactional() {
        return false;
    }
}
