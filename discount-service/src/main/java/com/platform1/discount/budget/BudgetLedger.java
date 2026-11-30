package com.platform1.discount.budget;

import java.math.BigDecimal;

/**
 * Spends from a campaign budget, enforcing the campaign total and the per-user cap atomically.
 * Two implementations (plan Phase 5): {@link SqlBudgetLedger} (Option A) and RedisBudgetLedger (Option B).
 */
public interface BudgetLedger {

    /**
     * Called before the caller opens its database transaction. Redis loads the campaign state here, so the load's
     * SUM(redemptions) runs on autocommit and cannot see the caller's own uncommitted redemption row (which would
     * otherwise be counted twice). SQL: nothing to do.
     *
     * @throws BudgetRejectedException if the campaign is missing or not active
     */
    default void prepare(String campaignId) {}

    /**
     * Atomically checks and spends {@code amount}.
     *
     * @param reservationId unique per redemption (the idempotency key): Redis records the reservation as in flight
     *                      under it until it commits, is released, or expires
     *
     * @return a fencing token for {@link #release} (Redis: the load epoch; SQL: unused, 0)
     * @throws BudgetRejectedException if the spend is refused (nothing is spent)
     */
    long reserve(String campaignId, String userId, BigDecimal amount, String reservationId);

    /** A reservation with a random ID (tests, experiments): it can only be settled by commit or by expiry. */
    default long reserve(String campaignId, String userId, BigDecimal amount) {
        return reserve(campaignId, userId, amount, java.util.UUID.randomUUID().toString());
    }

    /**
     * Gives back a spend that was reserved but could not be recorded (compensation). Implementations ignore a token
     * from an older state (for example, before a Redis reload), because that state no longer contains the spend.
     */
    void release(String campaignId, String userId, BigDecimal amount, long token, String reservationId);

    default void release(String campaignId, String userId, BigDecimal amount, long token) {
        release(campaignId, userId, amount, token, null);
    }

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
