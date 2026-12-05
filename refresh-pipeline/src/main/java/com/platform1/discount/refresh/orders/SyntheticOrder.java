package com.platform1.discount.refresh.orders;

import java.time.Instant;

/**
 * One SYNTHETIC order of one user, as a row of {@code refresh.order_history}.
 *
 * @param orderSeq     1 = the user's first order
 * @param status       as stored: PLACED, CANCELLED or REFUNDED
 * @param stateVersion the user's order-state version right after this order's latest change
 */
public record SyntheticOrder(String userId, int orderSeq, String status, Instant placedAt, long stateVersion) {
}
