package com.platform1.discount.entitlement;

import com.platform1.discount.migration.entitlement.RepeatTiers;

/**
 * Loyalty tier of a returning buyer, derived from the number of countable orders. The thresholds live in
 * {@link RepeatTiers} (migration-core), shared with the toolkit's seeder, so the two can never disagree.
 */
public enum RepeatTier {
    NONE,
    BRONZE,
    SILVER,
    GOLD;

    public static RepeatTier fromCountableOrders(int countableOrders) {
        return valueOf(RepeatTiers.forCountableOrders(countableOrders));
    }
}
