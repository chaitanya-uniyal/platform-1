package com.platform1.discount.refresh.metrics;

import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.WriteThrottle;
import com.platform1.discount.refresh.throttle.AdaptiveThrottle;
import com.platform1.discount.refresh.worker.LeaseStore;
import com.platform1.discount.refresh.worker.WorkerEvents;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The work command's meters (I3a Phase 8), all prefixed {@code refresh_} in Prometheus:
 * <ul>
 *   <li>{@code refresh_cycle_shards{state}}: the CYCLE's shards (all processes), sampled from refresh.shards: done,
 *       leased (a live lease), claimable (PENDING or an expired lease), failed. Every process reports the same values:
 *       aggregate with max, never sum.</li>
 *   <li>THIS process's work: {@code refresh_shards_completed_total}, {@code refresh_users_processed_total},
 *       {@code refresh_orders_processed_total} (per completed shard), {@code refresh_leases_lost_total},
 *       {@code refresh_shard_failures_total{state}}, {@code refresh_rows_changed_total} (per completed shard: rows
 *       it changed, or in a dry run would change).</li>
 *   <li>Writes, per committed batch: {@code refresh_rows_written_total} (rows sent to the store) and
 *       {@code refresh_store_write_seconds_total} (what the store took for them: the upserts and the commit). Their
 *       rates' ratio is the throttle's own signal, the store's write latency per row.</li>
 *   <li>Throttle: {@code refresh_throttle_rate_rows_per_second}, {@code refresh_throttle_cuts_total},
 *       {@code refresh_throttle_wait_seconds_total}.</li>
 *   <li>{@code refresh_work_cycle_id}, {@code refresh_work_workers}.</li>
 * </ul>
 */
public final class WorkMetrics implements WorkerEvents {

    private final Counter completed;
    private final Counter users;
    private final Counter orders;
    private final Counter leasesLost;
    private final MeterRegistry registry;
    private final Counter rowsWritten;
    private final Counter rowsChanged;
    private final Counter storeWriteSeconds;
    private final AtomicLong done = new AtomicLong();
    private final AtomicLong leased = new AtomicLong();
    private final AtomicLong claimable = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    public WorkMetrics(MeterRegistry registry, long cycleId, int workers, AdaptiveThrottle throttle) {
        this.registry = registry;
        completed = Counter.builder("refresh.shards.completed").description("shards this process completed")
                .register(registry);
        users = Counter.builder("refresh.users.processed").description("users of the shards this process completed")
                .register(registry);
        orders = Counter.builder("refresh.orders.processed").description("orders of the shards this process completed")
                .register(registry);
        leasesLost = Counter.builder("refresh.leases.lost").description("shards this process lost to another worker")
                .register(registry);
        rowsWritten = Counter.builder("refresh.rows.written").description("entitlement rows sent in committed batches")
                .register(registry);
        rowsChanged = Counter.builder("refresh.rows.changed")
                .description("rows the completed shards changed (in a dry run: would change)").register(registry);
        storeWriteSeconds = Counter.builder("refresh.store.write.seconds")
                .description("time the store took for the committed batches' upserts and commits").register(registry);
        shardGauge("done", done);
        shardGauge("leased", leased);
        shardGauge("claimable", claimable);
        shardGauge("failed", failed);
        Gauge.builder("refresh.work.cycle.id", () -> cycleId).description("the cycle this process works on")
                .register(registry);
        Gauge.builder("refresh.work.workers", () -> workers).description("worker threads in this process")
                .register(registry);
        Gauge.builder("refresh.throttle.rate", throttle, AdaptiveThrottle::rate).baseUnit("rows.per.second")
                .description("the write throttle's current rate (per process)").register(registry);
        FunctionCounter.builder("refresh.throttle.cuts", throttle, t -> t.summary().decreases())
                .description("multiplicative decreases of the throttle's rate").register(registry);
        FunctionCounter.builder("refresh.throttle.wait.seconds", throttle, t -> t.summary().waitedNanos() / 1e9)
                .description("time workers waited for the throttle (all workers)").register(registry);
    }

    private void shardGauge(String state, AtomicLong value) {
        Gauge.builder("refresh.cycle.shards", value, AtomicLong::get).tag("state", state)
                .description("the cycle's shards by state (all processes)").register(registry);
    }

    /** One reading of the cycle's shards. */
    public void shards(LeaseStore.Progress p) {
        done.set(p.completed());
        leased.set(p.leased());
        claimable.set(p.claimable());
        failed.set(p.failed());
    }

    /** Counts every committed batch's rows and store time, then passes them on to the throttle. */
    public WriteThrottle meter(WriteThrottle throttle) {
        return new WriteThrottle() {
            @Override
            public long acquire(int rows) {
                return throttle.acquire(rows);
            }

            @Override
            public void record(int rows, long writeNanos) {
                rowsWritten.increment(rows);
                storeWriteSeconds.increment(writeNanos / 1e9);
                throttle.record(rows, writeNanos);
            }
        };
    }

    @Override
    public void shardCompleted(RangeResult result) {
        completed.increment();
        users.increment(result.users());
        orders.increment(result.orders());
        rowsChanged.increment(result.written());
    }

    @Override
    public void leaseLost() {
        leasesLost.increment();
    }

    @Override
    public void storeOutage() {
        registry.counter("refresh.store.outages").increment();
    }

    @Override
    public void shardFailed(String newState) {
        registry.counter("refresh.shard.failures", "state", newState).increment();
    }

    /** For the RESULT line and tests. */
    public double rowsWritten() {
        return rowsWritten.count();
    }
}
