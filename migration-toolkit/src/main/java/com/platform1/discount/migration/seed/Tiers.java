package com.platform1.discount.migration.seed;

/**
 * The repeat-tier thresholds of discount-service ({@code com.platform1.discount.entitlement.RepeatTier}): NONE for 0
 * countable orders, BRONZE 1-2, SILVER 3-9, GOLD 10+. Duplicated because this module cannot depend on the service's
 * executable jar; a change there must be made here too (HANDBOOK, Initiative 2 Phase 1, open issue).
 */
final class Tiers {

    static final int SILVER_FROM = 3;
    static final int GOLD_FROM = 10;

    private Tiers() {
    }

    static String forCountableOrders(long countable) {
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
