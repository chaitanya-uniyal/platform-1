package com.platform1.discount.cache;

/** The two cache servers during the move from Redis to Dragonfly (Initiative 2, Phase 7). */
public enum CacheTier {
    REDIS, DRAGONFLY;

    /** Metric tag value. */
    public String tag() {
        return name().toLowerCase();
    }
}
