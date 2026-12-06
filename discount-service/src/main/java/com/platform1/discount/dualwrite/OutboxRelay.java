package com.platform1.discount.dualwrite;

import com.platform1.discount.cache.CachingEntitlementReader;
import com.platform1.discount.dualwrite.EntitlementOutbox.Pending;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Delivers what the outbox still owes ScyllaDB: every {@code relay-interval} it claims due rows (older than
 * {@code relay-min-age}, so an after-commit write still in flight is not raced), writes them, deletes the ones
 * ScyllaDB acknowledged and reschedules the rest with exponential backoff (capped). It never connects to ScyllaDB when
 * there is nothing to deliver. Runs whatever the current strategy: rows owed before a switch back to OLD_ONLY are
 * still delivered (harmless: the writes are versioned).
 *
 * <p>Metrics: {@code entitlement.outbox.pending} (rows) and {@code entitlement.outbox.oldest.age} (seconds): the
 * ScyllaDB lag that a parity dashboard would alert on; {@code entitlement.outbox.delivered} and {@code .failed}.
 */
@Component
public class OutboxRelay implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final EntitlementOutbox outbox;
    private final ScyllaConnection scylla;
    private final DualWriteProperties props;
    private final MeterRegistry metrics;
    private final CachingEntitlementReader cache;
    private final AtomicReference<EntitlementOutbox.Backlog> backlog = new AtomicReference<>(new EntitlementOutbox.Backlog(0, 0));
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    public OutboxRelay(EntitlementOutbox outbox, ScyllaConnection scylla, DualWriteProperties props, MeterRegistry metrics,
                       CachingEntitlementReader cache) {
        this.outbox = outbox;
        this.scylla = scylla;
        this.props = props;
        this.metrics = metrics;
        this.cache = cache;
        Gauge.builder("entitlement.outbox.pending", backlog, b -> b.get().rows())
                .description("ScyllaDB writes the outbox still owes").register(metrics);
        Gauge.builder("entitlement.outbox.oldest.age", backlog, b -> b.get().oldestAgeSeconds()).baseUnit("seconds")
                .description("Age of the oldest owed ScyllaDB write").register(metrics);
    }

    /** One pass; returns the number of rows delivered. Public for tests and drills. */
    public int relayOnce() {
        List<Pending> due = outbox.claimDue(props.relayBatch(), props.relayMinAge(), props.relayMaxBackoff());
        int delivered = 0;
        if (!due.isEmpty()) {
            Optional<ScyllaEntitlementStore> store = scylla.store();
            if (store.isEmpty()) {
                due.forEach(p -> outbox.retryLater(p.id(), props.connectRetryInterval(), "ScyllaDB not connected"));
            } else {
                List<CompletableFuture<Boolean>> writes = due.stream().map(p -> store.get().upsertAsync(p.row())
                        .toCompletableFuture()
                        .handle((ok, error) -> settle(p, error))).toList();
                for (CompletableFuture<Boolean> w : writes) {
                    if (w.join()) {
                        delivered++;
                    }
                }
            }
        }
        backlog.set(outbox.backlog());
        return delivered;
    }

    private boolean settle(Pending p, Throwable error) {
        if (error == null) {
            outbox.delete(p.id());
            cache.invalidate(p.row().userId(), p.row().version());   // as after-commit delivery: a read in the gap may have cached the older row
            metrics.counter("entitlement.outbox.delivered").increment();
            return true;
        }
        long backoffMs = Math.min(props.relayMaxBackoff().toMillis(),
                props.relayInterval().toMillis() << Math.min(20, p.attempts() - 1));
        outbox.retryLater(p.id(), Duration.ofMillis(backoffMs), error.getMessage());
        metrics.counter("entitlement.outbox.failed").increment();
        return false;
    }

    @Override
    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "outbox-relay");
            t.setDaemon(true);
            return t;
        });
        long every = props.relayInterval().toMillis();
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                // A full batch means more is probably waiting: keep going (up to 50 passes) instead of waiting for
                // the next tick, so a backlog drains at the speed ScyllaDB accepts, not 200 rows per interval.
                int n = 0;
                for (int pass = 0, delivered = props.relayBatch(); pass < 50 && delivered == props.relayBatch(); pass++) {
                    delivered = relayOnce();
                    n += delivered;
                }
                if (n > 0) {
                    log.info("outbox relay delivered {} ScyllaDB writes; {} still owed", n, backlog.get().rows());
                }
            } catch (RuntimeException e) {
                log.warn("outbox relay pass failed (next in {} ms): {}", every, e.getMessage());
            }
        }, every, every, TimeUnit.MILLISECONDS);
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        scheduler.shutdown();
        try {
            scheduler.awaitTermination(10, TimeUnit.SECONDS);   // let a pass in progress finish (graceful shutdown)
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
