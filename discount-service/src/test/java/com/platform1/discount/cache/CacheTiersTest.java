package com.platform1.discount.cache;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.rollout.FlagState;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class CacheTiersTest {

    static long onDragonfly(CacheWrites writes, int pct) {
        FlagState flag = new FlagState(pct, false);
        return IntStream.range(0, 10_000).filter(i -> CacheTiers.route("usr-" + i, writes, flag) == CacheTier.DRAGONFLY).count();
    }

    @Test
    void onlyAWrittenTierIsReadAndBetweenTwoTheHashDecides() {
        assertThat(onDragonfly(CacheWrites.REDIS_ONLY, 100)).isZero();          // Dragonfly not written: never read
        assertThat(onDragonfly(CacheWrites.DRAGONFLY_ONLY, 0)).isEqualTo(10_000); // Redis not written: never read
        assertThat(onDragonfly(CacheWrites.BOTH, 0)).isZero();
        assertThat(onDragonfly(CacheWrites.BOTH, 100)).isEqualTo(10_000);
        assertThat(onDragonfly(CacheWrites.BOTH, 10)).isBetween(900L, 1_100L);
    }

    @Test
    void theStagesWriteTheTiersTheyName() {
        assertThat(CacheWrites.REDIS_ONLY.tiers()).containsExactly(CacheTier.REDIS);
        assertThat(CacheWrites.BOTH.tiers()).containsExactly(CacheTier.REDIS, CacheTier.DRAGONFLY);
        assertThat(CacheWrites.DRAGONFLY_ONLY.tiers()).containsExactly(CacheTier.DRAGONFLY);
    }
}
