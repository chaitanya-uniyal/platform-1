package com.platform1.discount.refresh.compute;

/**
 * The entitlement a user's order history implies: what a refresh writes. {@code version} is the history's order-state
 * version (the same counter the event path stores), so a stored row with a HIGHER version is newer than the history
 * and must not be overwritten.
 */
public record RecomputedEntitlement(String userId, boolean firstOrderEligible, String repeatTier, long version) {
}
