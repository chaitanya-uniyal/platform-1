package com.platform1.discount.refresh.plan;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code plan.*} (defaults in application.yml).
 *
 * @param strategy COST (the default) or EQUAL_USERS (the naive plan, for comparison)
 * @param shards   about this many shards (the target is the total divided by it; heavy users can add a few)
 * @param cycleId  the plan measure-plan runs
 */
@ConfigurationProperties("plan")
public record PlanProperties(PlanStrategy strategy, int shards, long cycleId) {
}
