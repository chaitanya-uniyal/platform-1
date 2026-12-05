package com.platform1.discount.migration.seed;

import com.platform1.discount.migration.entitlement.RepeatTiers;

import java.time.Instant;

/**
 * One SYNTHETIC user and the entitlement row it seeds.
 *
 * @param rank         1 = the most active user
 * @param userId       the primary key; its order is unrelated to the rank (see {@link SyntheticPopulation})
 * @param ordersPlaced orders ever placed, at least 1
 * @param cancelled    of those, cancelled (they do not count)
 * @param version      order state changes so far: one per placement plus one per cancellation
 * @param registeredAt when the user registered ({@code known_users.created_at})
 * @param updatedAt    the last order state change ({@code entitlements.updated_at})
 */
public record SyntheticUser(
        int rank,
        String userId,
        long ordersPlaced,
        long cancelled,
        long version,
        Instant registeredAt,
        Instant updatedAt) {

    public long countableOrders() {
        return ordersPlaced - cancelled;
    }

    /** First-order eligible: no countable order (every order cancelled), Initiative 1 Phase 1. */
    public boolean firstOrderEligible() {
        return countableOrders() == 0;
    }

    public String repeatTier() {
        return RepeatTiers.forCountableOrders(countableOrders());
    }
}
