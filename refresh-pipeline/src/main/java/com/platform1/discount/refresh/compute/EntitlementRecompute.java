package com.platform1.discount.refresh.compute;

import com.platform1.discount.migration.entitlement.CountableOrders;
import com.platform1.discount.migration.entitlement.RepeatTiers;

/**
 * Folds ONE user's orders, in any order, into the entitlement they imply, with the rules the event path uses
 * ({@link CountableOrders}, {@link RepeatTiers}). Every order in a user's history is linked to the account (that is how
 * it got a user_id), so it counts unless it was cancelled. Not thread-safe: one instance per user, in one loop.
 */
public final class EntitlementRecompute {

    private final String userId;
    private long orders;
    private long countable;
    private long version;

    public EntitlementRecompute(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId must not be blank");
        }
        this.userId = userId;
    }

    public String userId() {
        return userId;
    }

    /** @throws IllegalArgumentException for an unknown status or a version below 1 (the row is corrupt: stop) */
    public void add(String status, long stateVersion) {
        if (stateVersion < 1) {
            throw new IllegalArgumentException("state_version must be >= 1, was " + stateVersion + " for " + userId);
        }
        if (CountableOrders.counts(status, true)) {
            countable++;
        }
        version = Math.max(version, stateVersion);
        orders++;
    }

    /** Orders folded so far: the work this user cost. */
    public long orders() {
        return orders;
    }

    /** @throws IllegalStateException without any order: such a user has no history, hence nothing to recompute */
    public RecomputedEntitlement result() {
        if (orders == 0) {
            throw new IllegalStateException("no orders folded for " + userId);
        }
        return new RecomputedEntitlement(userId, countable == 0, RepeatTiers.forCountableOrders(countable), version);
    }
}
