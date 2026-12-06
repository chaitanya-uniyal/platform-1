package com.platform1.discount.refresh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.WriteThrottle;
import com.platform1.discount.refresh.throttle.AdaptiveThrottle;
import com.platform1.discount.refresh.throttle.ThrottleProperties;
import com.platform1.discount.refresh.worker.LeaseStore;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The meter names here are what infra/grafana/dashboards/refresh-pipeline.json and the alert rules query. */
class WorkMetricsTest {

    final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    final AdaptiveThrottle throttle = new AdaptiveThrottle(new ThrottleProperties(10_000, 2_000, true, 100, 0.5, 1_000,
            Duration.ofSeconds(1), 500, 2));
    final WorkMetrics metrics = new WorkMetrics(registry, 46, 8, throttle);

    @Test
    void countsWhatTheWorkersReport() {
        metrics.shardCompleted(new RangeResult(5_000, 20_000, 1_200, 3_800, 1, 2));
        metrics.shardCompleted(new RangeResult(1_000, 4_000, 0, 1_000, 1, 2));
        metrics.leaseLost();
        metrics.shardFailed("PENDING");
        metrics.shardFailed("FAILED");
        metrics.storeOutage();
        metrics.shards(new LeaseStore.Progress(1_000, 990, 8, 1, 1));

        String text = registry.scrape();
        assertThat(text).contains(
                "refresh_shards_completed_total 2.0",
                "refresh_users_processed_total 6000.0",
                "refresh_orders_processed_total 24000.0",
                "refresh_leases_lost_total 1.0",
                "refresh_shard_failures_total{state=\"PENDING\"} 1.0",
                "refresh_shard_failures_total{state=\"FAILED\"} 1.0",
                "refresh_store_outages_total 1.0",
                "refresh_cycle_shards{state=\"done\"} 990.0",
                "refresh_cycle_shards{state=\"leased\"} 8.0",
                "refresh_cycle_shards{state=\"claimable\"} 1.0",
                "refresh_cycle_shards{state=\"failed\"} 1.0",
                "refresh_work_cycle_id 46.0",
                "refresh_work_workers 8.0",
                "refresh_throttle_rate_rows_per_second 10000.0",
                "refresh_throttle_cuts_total 0.0",
                "refresh_throttle_wait_seconds_total 0.0");
    }

    @Test
    void theMeteredThrottleCountsCommittedRowsAndStoreTimeAndPassesThemOn() {
        List<long[]> passedOn = new ArrayList<>();
        WriteThrottle inner = new WriteThrottle() {
            @Override
            public long acquire(int rows) {
                return rows * 10L;
            }

            @Override
            public void record(int rows, long writeNanos) {
                passedOn.add(new long[] {rows, writeNanos});
            }
        };
        WriteThrottle metered = metrics.meter(inner);
        assertThat(metered.acquire(7)).isEqualTo(70);
        metered.record(1_000, 25_000_000);   // 25 us per row
        metered.record(500, 12_500_000);

        assertThat(passedOn).hasSize(2);
        assertThat(metrics.rowsWritten()).isEqualTo(1_500);
        assertThat(registry.scrape()).contains("refresh_rows_written_total 1500.0",
                "refresh_store_write_seconds_total 0.0375");
    }
}
