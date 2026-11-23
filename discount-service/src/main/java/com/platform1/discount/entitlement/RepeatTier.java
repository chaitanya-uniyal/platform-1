package com.platform1.discount.entitlement;

/**
 * Loyalty tier of a returning buyer, derived from the number of countable orders.
 * Thresholds are product-tunable defaults (synthetic), kept in one place so they are easy to change.
 */
public enum RepeatTier {
    NONE,
    BRONZE,
    SILVER,
    GOLD;

    private static final int SILVER_FROM = 3;
    private static final int GOLD_FROM = 10;

    public static RepeatTier fromCountableOrders(int countableOrders) {
        if (countableOrders < 0) {
            throw new IllegalArgumentException("countableOrders must be >= 0, was " + countableOrders);
        }
        if (countableOrders == 0) {
            return NONE;
        }
        if (countableOrders < SILVER_FROM) {
            return BRONZE;
        }
        return countableOrders < GOLD_FROM ? SILVER : GOLD;
    }
}
