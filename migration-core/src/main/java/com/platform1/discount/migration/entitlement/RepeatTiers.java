package com.platform1.discount.migration.entitlement;

/**
 * The repeat-tier thresholds, in ONE place for discount-service ({@code RepeatTier}) and the toolkit's seeder: NONE for
 * 0 countable orders, BRONZE 1-2, SILVER 3-9, GOLD 10+ (product-tunable defaults, SYNTHETIC). They used to be
 * duplicated, held together only by a test that could not see the service (I2 Phase 1 open issue).
 */
public final class RepeatTiers {

    public static final int SILVER_FROM = 3;
    public static final int GOLD_FROM = 10;

    private RepeatTiers() {
    }

    /** The tier name, as stored in both entitlement stores. */
    public static String forCountableOrders(long countable) {
        if (countable < 0) {
            throw new IllegalArgumentException("countable orders must be >= 0, was " + countable);
        }
        if (countable == 0) {
            return "NONE";
        }
        if (countable < SILVER_FROM) {
            return "BRONZE";
        }
        return countable < GOLD_FROM ? "SILVER" : "GOLD";
    }
}
