package com.platform1.discount.dualwrite;

import com.platform1.discount.cache.CachingEntitlementReader;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The entitlement store for the write path, with pluggable {@link WriteStrategy write strategies}. Called inside the
 * consumer's PostgreSQL transaction, with the strategy read ONCE per event (a switch never splits one event).
 *
 * <p>DUAL_OLD_PRIMARY, the partial-failure case: the PostgreSQL write and an outbox row commit together; after the
 * commit, the ScyllaDB write is sent asynchronously and the outbox row deleted when ScyllaDB acknowledges. If ScyllaDB
 * fails, is down, or the process dies first, the row stays and {@link OutboxRelay} delivers it later. ScyllaDB never
 * fails the event, and nothing owed is lost.
 *
 * <p>DUAL_NEW_PRIMARY and NEW_ONLY: ScyllaDB is written first, synchronously, inside the transaction: if it fails,
 * the exception rolls the transaction back (no dedupe row) and the event is retried; if PostgreSQL fails after
 * ScyllaDB succeeded, the retry finds ScyllaDB already at the event's version, so the event is stale there, and
 * {@link #catchUpOld} copies ScyllaDB's row to PostgreSQL (only if newer). Kafka redelivery is the retry queue here; no
 * outbox is needed. (Before I2 Phase 8 the retry stopped at "stale" and PostgreSQL kept the old version: drill 2.)
 */
@Component
public class DualWriteEntitlementRepository implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DualWriteEntitlementRepository.class);

    private final EntitlementRepository old;
    private final ScyllaConnection scylla;
    private final EntitlementOutbox outbox;
    private final MeterRegistry metrics;
    private final CachingEntitlementReader cache;
    // Small and bounded: after-commit deliveries only delete outbox rows; when it is full the relay takes over.
    private final ThreadPoolExecutor afterCommit = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(10_000), r -> {
                Thread t = new Thread(r, "dualwrite-after-commit");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.DiscardPolicy());

    public DualWriteEntitlementRepository(EntitlementRepository old, ScyllaConnection scylla, EntitlementOutbox outbox,
                                          MeterRegistry metrics, CachingEntitlementReader cache) {
        this.old = old;
        this.scylla = scylla;
        this.outbox = outbox;
        this.metrics = metrics;
        this.cache = cache;
    }

    /** The current entitlement from the store that is the source of truth under {@code strategy}. */
    public Optional<Entitlement> find(String userId, WriteStrategy strategy) {
        if (!strategy.newIsPrimary()) {
            return old.find(userId);
        }
        return scylla.requireStore().find(userId).map(DualWriteEntitlementRepository::toEntitlement);
    }

    /**
     * Writes {@code next} under {@code strategy}; must run inside the event's transaction.
     *
     * @return false only if the source of truth already had this version or a newer one (stale)
     */
    public boolean write(Entitlement next, WriteStrategy strategy) {
        EntitlementRow row = toRow(next);
        switch (strategy) {
            case OLD_ONLY -> {
                return old.upsertIfNewer(next);
            }
            case DUAL_OLD_PRIMARY -> {
                boolean applied = old.upsertIfNewer(next);
                if (applied) {
                    long id = outbox.enqueue(row);
                    afterCommit(() -> deliver(id, row));
                }
                return applied;
            }
            case DUAL_NEW_PRIMARY -> {
                writeNew(scylla.requireStore(), row);
                old.upsertIfNewer(next);   // false only if PostgreSQL somehow had a newer version: the new store decides
                return true;
            }
            case NEW_ONLY -> {
                writeNew(scylla.requireStore(), row);
                return true;
            }
            default -> throw new IllegalStateException("unknown strategy " + strategy);
        }
    }

    /**
     * Under DUAL_NEW_PRIMARY, called when an event is stale against ScyllaDB (the source of truth), whose row is
     * {@code primary}: PostgreSQL may be behind because an earlier attempt of this event half-succeeded (ScyllaDB
     * written, PostgreSQL failed and rolled back). Writes {@code primary} to PostgreSQL if newer; a no-op otherwise.
     * Must run inside the event's transaction.
     *
     * @return true if PostgreSQL changed (the caller evicts the cache after commit)
     */
    public boolean catchUpOld(Entitlement primary, WriteStrategy strategy) {
        if (strategy != WriteStrategy.DUAL_NEW_PRIMARY || primary.version() == 0) {
            return false;   // PostgreSQL is primary, not written (NEW_ONLY), or ScyllaDB has no row for this user
        }
        boolean applied = old.upsertIfNewer(primary);
        if (applied) {
            metrics.counter("entitlement.dualwrite.catchup", "store", "postgres").increment();
        }
        return applied;
    }

    private void writeNew(ScyllaEntitlementStore store, EntitlementRow row) {
        try {
            store.upsert(row);
            metrics.counter("entitlement.dualwrite.new", "path", "sync", "result", "ok").increment();
        } catch (RuntimeException e) {
            metrics.counter("entitlement.dualwrite.new", "path", "sync", "result", "failed").increment();
            throw e;
        }
    }

    /**
 * After commit: try ScyllaDB now; on success the outbox row is not needed any more, and the user's cache entry is
 * evicted again: the consumer evicted it at the commit, but a ScyllaDB-routed miss between that and this delivery
 * cached ScyllaDB's older row (read cutover, Phase 6).
 */
    private void deliver(long outboxId, EntitlementRow row) {
        Optional<ScyllaEntitlementStore> store = scylla.store();
        if (store.isEmpty()) {
            metrics.counter("entitlement.dualwrite.new", "path", "after-commit", "result", "unavailable").increment();
            return;   // the relay delivers it
        }
        store.get().upsertAsync(row).whenCompleteAsync((ok, error) -> {
            if (error == null) {
                outbox.delete(outboxId);
                cache.invalidate(row.userId(), row.version());   // a read in the gap may have cached ScyllaDB's older row

                metrics.counter("entitlement.dualwrite.new", "path", "after-commit", "result", "ok").increment();
            } else {
                metrics.counter("entitlement.dualwrite.new", "path", "after-commit", "result", "failed").increment();
                log.debug("after-commit ScyllaDB write failed for {}; left to the relay: {}", row.userId(), error.getMessage());
            }
        }, afterCommit);
    }

    private void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Executor executor = DualWriteEntitlementRepository.this.afterCommit;
                executor.execute(action);
            }
        });
    }

    public static EntitlementRow toRow(Entitlement e) {
        return new EntitlementRow(e.userId(), e.firstOrderEligible(), e.repeatTier().name(), e.version(), e.updatedAt());
    }

    public static Entitlement toEntitlement(EntitlementRow r) {
        return new Entitlement(r.userId(), r.firstOrderEligible(), RepeatTier.valueOf(r.repeatTier()), r.version(), r.updatedAt());
    }

    @Override
    public void destroy() {
        afterCommit.shutdown();
    }
}
