package com.platform1.discount.refresh.plan;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code plan.*} (defaults in application.yml).
 *
 * @param strategy COST (the default) or EQUAL_USERS (the naive plan, for comparison)
 * @param shards   about this many shards (the target is the total divided by it; heavy users can add a few)
 * @param cycleId  the plan measure-plan runs
 * @param fromKey  a slice's first user (inclusive); blank = from the lowest key (I3a Phase 8)
 * @param toKey    a slice's end (exclusive); blank = to above the highest key
 * @param dryRun   plan a DRY_RUN cycle: work computes and compares every user of it but writes no entitlement
 */
@ConfigurationProperties("plan")
public record PlanProperties(PlanStrategy strategy, int shards, long cycleId, String fromKey, String toKey,
                             boolean dryRun) {

    /** The slice to plan; {@link KeyRange#ALL} without bounds. */
    public KeyRange range() {
        return new KeyRange(fromKey, toKey);
    }
}
