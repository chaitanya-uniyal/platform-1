package com.platform1.discount.entitlement;

import java.time.Instant;
import java.util.Objects;

/**
 * The domain view of an {@code orders.placed} event (the Kafka contract is built in Phase 4).
 *
 * <p>Design choice (ADR 0001): the event carries the authoritative <em>snapshot</em>
 * {@code countableOrderCount} plus a per-user monotonic {@code version}, not a "delta" like
 * "this order was placed". A snapshot makes processing idempotent and order-tolerant: applying the
 * newest snapshot gives the right answer no matter how events were reordered or redelivered, and a
 * cancellation naturally restores eligibility when the count drops back to zero.
 */
public record OrderStateChange(
        String eventId,
        String userId,
        String orderId,
        OrderStatus status,
        int countableOrderCount,
        long version,
        Instant occurredAt) {

    public OrderStateChange {
        requireText(eventId, "eventId");
        requireText(userId, "userId");
        requireText(orderId, "orderId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(occurredAt, "occurredAt");
        if (countableOrderCount < 0) {
            throw new IllegalArgumentException("countableOrderCount must be >= 0");
        }
        if (version < 1) {
            throw new IllegalArgumentException("version must be >= 1 (0 is the initial, no-orders state)");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
