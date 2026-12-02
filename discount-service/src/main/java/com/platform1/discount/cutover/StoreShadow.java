package com.platform1.discount.cutover;

import com.platform1.discount.dualwrite.DualWriteEntitlementRepository;
import com.platform1.discount.dualwrite.NewStoreUnavailableException;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.SourceStore;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.RowComparison;
import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import com.platform1.discount.rollout.RolloutProperties;
import com.platform1.discount.rollout.ShadowPool;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Shadow reads for the read cutover ({@code new-store-reads.shadow = true}): the user was already served from one
 * store; read the other one in the background and compare, without touching the response.
 *
 * <p><b>One meaning of "different".</b> The comparison is {@link RowComparison}, the same one parity-scan,
 * parity-sample and the reconcile sweep use, so a class means the same thing on every dashboard: MISSING_IN_NEW,
 * STALE_IN_NEW, NEWER_IN_NEW, SAME_VERSION_DIFFERENT, MISSING_IN_OLD. PostgreSQL is always the "old" side and ScyllaDB
 * the "new" one, whichever served the user.
 *
 * <p><b>Recheck.</b> While both stores are written, one of them is briefly behind after every write (DUAL_OLD_PRIMARY:
 * the outbox delivers to ScyllaDB after the commit). So a difference is not counted at once: both stores are read
 * again {@code rollout.shadow-recheck-delay} later. Equal then: {@code outcome=transient} (a write in flight). Still
 * different: {@code outcome=confirmed}, counted under the class found at the recheck. Cutover steps are gated on
 * confirmed mismatches.
 *
 * <p><b>Rules for a shadow</b> ({@link ShadowPool}): its own small pool, a bounded queue (full = skipped and counted),
 * never an exception into the request, rate-limited logs.
 *
 * <p><b>Metrics</b>, all registered at start: {@code entitlement.read.shadow.comparisons},
 * {@code entitlement.read.shadow.mismatch{difference,outcome}}, {@code entitlement.read.shadow.errors} (a store read
 * failed), {@code entitlement.read.shadow.skipped{reason}}: {@code queue_full}, or {@code not_connected} while this
 * instance has no ScyllaDB session yet (it connects in the background on first use; I2 Phase 6 counted that second of
 * every switch as errors).
 */
@Component
public class StoreShadow {

    /** Both stores' current rows for one key. */
    record Pair(Optional<EntitlementRow> old, Optional<EntitlementRow> neu) {
        Difference difference() {
            return RowComparison.compare(old, neu);
        }
    }

    /** Reads one key from one store; throws if the store cannot answer. */
    interface StoreReader {
        Optional<Entitlement> read(SourceStore store, String userId);
    }

    private static final Logger log = LoggerFactory.getLogger(StoreShadow.class);

    private final Executor executor;
    private final Consumer<Runnable> recheckLater;
    private final Counter comparisons, errors, skippedQueueFull, skippedNotConnected;
    private final Map<Difference, Map<String, Counter>> mismatches = new EnumMap<>(Difference.class);
    private final ShadowPool.LogLimiter logs = new ShadowPool.LogLimiter(10);

    @Autowired
    public StoreShadow(RolloutProperties props, MeterRegistry metrics) {
        this(ShadowPool.bounded("store-shadow", props.shadowThreads(), props.shadowQueue()),
                ShadowPool.delayed("store-shadow-recheck", props.shadowRecheckDelay(), props.shadowQueue()), metrics);
    }

    /** Test seam: a direct executor and an immediate (or captured) recheck make it deterministic. */
    StoreShadow(Executor executor, Consumer<Runnable> recheckLater, MeterRegistry metrics) {
        this.executor = executor;
        this.recheckLater = recheckLater;
        this.comparisons = metrics.counter("entitlement.read.shadow.comparisons");
        this.errors = metrics.counter("entitlement.read.shadow.errors");
        this.skippedQueueFull = metrics.counter("entitlement.read.shadow.skipped", "reason", "queue_full");
        this.skippedNotConnected = metrics.counter("entitlement.read.shadow.skipped", "reason", "not_connected");
        for (Difference d : Difference.values()) {
            if (d.isMismatch()) {
                mismatches.put(d, Map.of(
                        "confirmed", metrics.counter("entitlement.read.shadow.mismatch", "difference", d.name(), "outcome", "confirmed"),
                        "transient", metrics.counter("entitlement.read.shadow.mismatch", "difference", d.name(), "outcome", "transient")));
            }
        }
    }

    /** Never throws and never blocks. {@code served} is what the user got from {@code servedBy}. */
    public void submit(String userId, SourceStore servedBy, Optional<Entitlement> served, StoreReader stores) {
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        try {
            executor.execute(() -> {
                if (mdc != null) {
                    MDC.setContextMap(mdc);
                }
                try {
                    compare(userId, servedBy, served, stores);
                } finally {
                    MDC.clear();
                }
            });
        } catch (RejectedExecutionException e) {
            skippedQueueFull.increment();
        }
    }

    private void compare(String userId, SourceStore servedBy, Optional<Entitlement> served, StoreReader stores) {
        try {
            SourceStore other = servedBy == SourceStore.POSTGRES ? SourceStore.SCYLLA : SourceStore.POSTGRES;
            Optional<EntitlementRow> servedRow = served.map(DualWriteEntitlementRepository::toRow);
            Optional<EntitlementRow> otherRow = stores.read(other, userId).map(DualWriteEntitlementRepository::toRow);
            Pair first = servedBy == SourceStore.POSTGRES ? new Pair(servedRow, otherRow) : new Pair(otherRow, servedRow);
            if (first.difference().isMismatch()) {
                recheckLater.accept(() -> recheck(userId, first, stores));
            }
            comparisons.increment();
        } catch (NewStoreUnavailableException e) {
            skippedNotConnected.increment();   // nothing to compare with yet; not a failure of either store
        } catch (RuntimeException e) {
            errors.increment();
            if (logs.tryAcquire()) {
                log.warn("Store shadow read failed for user={}", userId, e);
            }
        }
    }

    private void recheck(String userId, Pair first, StoreReader stores) {
        try {
            Function<SourceStore, Optional<EntitlementRow>> read = s -> stores.read(s, userId).map(DualWriteEntitlementRepository::toRow);
            Pair now = new Pair(read.apply(SourceStore.POSTGRES), read.apply(SourceStore.SCYLLA));
            Difference d = now.difference();
            if (!d.isMismatch()) {
                mismatches.get(first.difference()).get("transient").increment();
                return;
            }
            mismatches.get(d).get("confirmed").increment();
            if (logs.tryAcquire()) {
                log.warn("Store shadow mismatch user={} difference={} postgres={} scylla={} (first look: {})", userId, d,
                        now.old().orElse(null), now.neu().orElse(null), first.difference());
            }
        } catch (NewStoreUnavailableException e) {
            skippedNotConnected.increment();
        } catch (RuntimeException e) {
            errors.increment();
        }
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        if (executor instanceof ThreadPoolExecutor pool) {
            pool.shutdown();
            pool.awaitTermination(2, TimeUnit.SECONDS);
        }
    }
}
