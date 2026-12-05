package com.platform1.discount.refresh.plan;

/** How shard boundaries are chosen. */
public enum PlanStrategy {
    /** Equal estimated cost per shard (the measured model). */
    COST,
    /** Equal user count per shard: the naive plan, kept to show why it is not enough. */
    EQUAL_USERS
}
