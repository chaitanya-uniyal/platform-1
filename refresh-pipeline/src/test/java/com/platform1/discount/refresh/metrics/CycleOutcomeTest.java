package com.platform1.discount.refresh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.refresh.worker.LeaseStore;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class CycleOutcomeTest {

    @Test
    void anOutcomeWithAFinishedCycleInPrometheusTextFormat() {
        CycleOutcome o = new CycleOutcome(47, new LeaseStore.Progress(1_000, 999, 0, 1, 0), 46L, 1_764_950_400.25, 82.5,
                Duration.ofHours(24));
        assertThat(o.exposition()).isEqualTo("""
                # HELP refresh_cycle_shards The cycle's shards by state when a work process ended.
                # TYPE refresh_cycle_shards gauge
                refresh_cycle_shards{state="done"} 999
                refresh_cycle_shards{state="leased"} 0
                refresh_cycle_shards{state="claimable"} 0
                refresh_cycle_shards{state="failed"} 1
                # HELP refresh_cycle_id The cycle the last work process ran.
                # TYPE refresh_cycle_id gauge
                refresh_cycle_id 47.000
                # HELP refresh_cycle_last_success_cycle_id The latest DONE cycle.
                # TYPE refresh_cycle_last_success_cycle_id gauge
                refresh_cycle_last_success_cycle_id 46.000
                # HELP refresh_cycle_last_success_timestamp_seconds When the latest DONE cycle finished (Unix time).
                # TYPE refresh_cycle_last_success_timestamp_seconds gauge
                refresh_cycle_last_success_timestamp_seconds 1764950400.250
                # HELP refresh_cycle_last_duration_seconds How long the latest DONE cycle ran.
                # TYPE refresh_cycle_last_duration_seconds gauge
                refresh_cycle_last_duration_seconds 82.500
                # HELP refresh_cycle_interval_seconds How often a cycle is meant to start.
                # TYPE refresh_cycle_interval_seconds gauge
                refresh_cycle_interval_seconds 86400.000
                """);
    }

    @Test
    void withoutAnyFinishedCycleTheLastSuccessIsAbsentNotZero() {   // 0 would read as "finished in 1970": overdue
        String text = new CycleOutcome(1, new LeaseStore.Progress(4, 0, 0, 0, 4), null, null, null,
                Duration.ofMinutes(90)).exposition();
        assertThat(text).doesNotContain("last_success", "last_duration").contains("refresh_cycle_interval_seconds 5400.000");
    }
}
