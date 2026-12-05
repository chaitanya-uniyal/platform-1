package com.platform1.discount.refresh.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class MakespanAndContiguityTest {

    @Test
    void lptPutsTheLongestShardsFirstOnTheLeastLoadedWorker() {
        double[] d = {7, 5, 4, 3, 3, 2};
        assertThat(Makespan.lpt(d, 1)).isEqualTo(24);
        assertThat(Makespan.lpt(d, 2)).isEqualTo(12);      // 7+3+2 | 5+4+3
        assertThat(Makespan.lpt(d, 3)).isEqualTo(9);       // 7+2 | 5+3 | 4+3
        assertThat(Makespan.lowerBound(d, 3)).isEqualTo(8);
        assertThat(Makespan.lpt(new double[] {100, 1, 1, 1}, 8)).isEqualTo(100);   // one big shard is the floor
        assertThat(Makespan.lowerBound(new double[] {100, 1, 1, 1}, 8)).isEqualTo(100);
        assertThatThrownBy(() -> Makespan.lpt(d, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aPlanMustCoverEveryKeyWithoutGapsOrOverlaps() {
        PlanStore.requireContiguous(List.of(shard(1, null, "b"), shard(2, "b", "m"), shard(3, "m", null)));
        PlanStore.requireContiguous(List.of(shard(1, null, null)));

        assertRefused(List.of());
        assertRefused(List.of(shard(1, "a", null)));                                   // misses keys below "a"
        assertRefused(List.of(shard(1, null, "b"), shard(2, "b", "m")));              // misses keys from "m"
        assertRefused(List.of(shard(1, null, "b"), shard(2, "c", null)));             // gap [b, c)
        assertRefused(List.of(shard(1, null, "b"), shard(3, "b", null)));             // numbering
        assertRefused(List.of(shard(1, null, "b"), shard(2, null, null)));            // a second unbounded start
    }

    private static void assertRefused(List<ShardSpec> shards) {
        assertThatThrownBy(() -> PlanStore.requireContiguous(shards)).isInstanceOf(IllegalArgumentException.class);
    }

    private static ShardSpec shard(int no, String start, String end) {
        return new ShardSpec(no, start, end, 1, 1, 1);
    }
}
