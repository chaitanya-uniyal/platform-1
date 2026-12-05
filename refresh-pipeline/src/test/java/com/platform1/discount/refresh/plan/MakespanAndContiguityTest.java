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

    /** I3a Phase 8: a slice's plan starts at its from-key and ends at its to-key, exactly. */
    @Test
    void aSlicesPlanCoversExactlyTheSlice() {
        KeyRange slice = new KeyRange("c", "p");
        PlanStore.requireContiguous(List.of(shard(1, "c", "h"), shard(2, "h", "p")), slice);
        PlanStore.requireContiguous(List.of(shard(1, null, "h"), shard(2, "h", "p")), new KeyRange(" ", "p"));
        PlanStore.requireContiguous(List.of(shard(1, "c", null)), new KeyRange("c", null));

        assertThatThrownBy(() -> PlanStore.requireContiguous(List.of(shard(1, null, "h"), shard(2, "h", "p")), slice))
                .isInstanceOf(IllegalArgumentException.class);                    // starts below the slice
        assertThatThrownBy(() -> PlanStore.requireContiguous(List.of(shard(1, "c", "h"), shard(2, "h", null)), slice))
                .isInstanceOf(IllegalArgumentException.class);                    // runs past its end
    }

    @Test
    void aKeyRangeWritesItsOwnConditions() {
        assertThat(KeyRange.ALL.isAll()).isTrue();
        assertThat(KeyRange.ALL.where()).isEmpty();
        assertThat(new KeyRange("", null)).isEqualTo(KeyRange.ALL);
        assertThat(new KeyRange("a", null).where()).isEqualTo(" WHERE user_id >= ?");
        assertThat(new KeyRange(null, "b").where()).isEqualTo(" WHERE user_id < ?");
        assertThat(new KeyRange("a", "b").where()).isEqualTo(" WHERE user_id >= ? AND user_id < ?");
        assertThat(new KeyRange("a", "b").isAll()).isFalse();
        assertThat(new KeyRange("a", null)).hasToString("[a, +inf)");
        assertThat(KeyRange.ALL).hasToString("[-inf, +inf)");
    }

    private static void assertRefused(List<ShardSpec> shards) {
        assertThatThrownBy(() -> PlanStore.requireContiguous(shards)).isInstanceOf(IllegalArgumentException.class);
    }

    private static ShardSpec shard(int no, String start, String end) {
        return new ShardSpec(no, start, end, 1, 1, 1);
    }
}
