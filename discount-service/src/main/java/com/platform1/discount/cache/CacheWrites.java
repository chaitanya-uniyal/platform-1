package com.platform1.discount.cache;

import java.util.List;

/**
 * Which cache tiers receive every fill and every eviction (row {@code cache-writes} in {@code migration_settings},
 * guarded by Flyway V13). The cache's version of dual writes: Dragonfly cannot replicate back to Redis, so the
 * service itself keeps both tiers correct while reads move between them.
 * <pre>
 *   REDIS_ONLY      before the move (Dragonfly may be a REPLICA of Redis, warming with real keys)
 *   BOTH            both tiers written; reads ramp to Dragonfly by user hash (flag cache-dragonfly-reads) and back
 *   DRAGONFLY_ONLY  after a full traffic cycle on Dragonfly; Redis is no longer written (decommission)
 * </pre>
 */
public enum CacheWrites {
    REDIS_ONLY(List.of(CacheTier.REDIS)),
    BOTH(List.of(CacheTier.REDIS, CacheTier.DRAGONFLY)),
    DRAGONFLY_ONLY(List.of(CacheTier.DRAGONFLY));

    private final List<CacheTier> tiers;

    CacheWrites(List<CacheTier> tiers) {
        this.tiers = tiers;
    }

    public List<CacheTier> tiers() {
        return tiers;
    }

    public boolean writes(CacheTier tier) {
        return tiers.contains(tier);
    }
}
