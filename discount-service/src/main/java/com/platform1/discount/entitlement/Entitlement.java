package com.platform1.discount.entitlement;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

/**
 * The precomputed answer to "what is this user entitled to?". Immutable: applying a change returns a
 * new value, which keeps the concurrency story simple (no shared mutable state to lock).
 *
 * <p>{@code version} is the highest order-state version applied so far. It is the guard against
 * out-of-order and duplicate events: a change is applied only if strictly newer.
 *
 * <p>{@code updatedAt} is kept at MICROSECONDS, PostgreSQL's precision (I2 Phase 8, drill 4). In a Linux container the
 * clock has nanoseconds; PostgreSQL ROUNDS them to microseconds while the ScyllaDB path TRUNCATES to milliseconds, so
 * an instant like .589999700 became .590 in one store and .589 in the other: one version, two contents (1 row in 5,000
 * events). Truncating here, before either store sees it, makes both conversions start from the same value.
 */
public record Entitlement(
        String userId,
        boolean firstOrderEligible,
        RepeatTier repeatTier,
        long version,
        Instant updatedAt) {

    public Entitlement {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId must not be blank");
        }
        Objects.requireNonNull(repeatTier, "repeatTier");
        Objects.requireNonNull(updatedAt, "updatedAt");
        updatedAt = updatedAt.truncatedTo(ChronoUnit.MICROS);
        if (version < 0) {
            throw new IllegalArgumentException("version must be >= 0");
        }
    }

    /** A user we have never seen: no countable orders, so first-order eligible, version 0. */
    public static Entitlement initial(String userId, Instant now) {
        return new Entitlement(userId, true, RepeatTier.NONE, 0, now);
    }

    /**
     * @return the new entitlement, or empty if the change is stale or a duplicate (version not newer).
     *         Callers treat empty as "nothing to write", never as an error.
     */
    public Optional<Entitlement> apply(OrderStateChange change, Instant now) {
        if (!userId.equals(change.userId())) {
            throw new IllegalArgumentException("change for user " + change.userId() + " applied to " + userId);
        }
        if (change.version() <= version) {
            return Optional.empty();
        }
        int n = change.countableOrderCount();
        return Optional.of(new Entitlement(userId, n == 0, RepeatTier.fromCountableOrders(n), change.version(), now));
    }
}
