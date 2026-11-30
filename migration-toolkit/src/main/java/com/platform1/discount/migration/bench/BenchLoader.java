package com.platform1.discount.migration.bench;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.platform1.discount.migration.seed.SyntheticUser;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads a population into a CQL store for the benchmark: asynchronous inserts, at most {@code inFlight} at once
 * (back-pressure: the loader waits instead of flooding the node), each {@code USING TIMESTAMP version}. A benchmark
 * loader, not the Phase 3 backfill: no checkpoints, no resume, no rate limit on a source.
 */
public final class BenchLoader {

    private static final Logger log = LoggerFactory.getLogger(BenchLoader.class);

    public long load(CqlSession session, String keyspace, Iterable<SyntheticUser> users, int inFlight) {
        PreparedStatement insert = session.prepare("INSERT INTO " + keyspace + ".entitlements "
                + "(user_id, first_order_eligible, repeat_tier, version, updated_at) VALUES (?, ?, ?, ?, ?) USING TIMESTAMP ?");
        Semaphore permits = new Semaphore(inFlight);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicLong done = new AtomicLong();
        long started = System.nanoTime();
        long sent = 0;
        for (SyntheticUser u : users) {
            if (failure.get() != null) {
                break;
            }
            permits.acquireUninterruptibly();
            session.executeAsync(insert.bind(u.userId(), u.firstOrderEligible(), u.repeatTier(), u.version(), u.updatedAt(), u.version()))
                    .whenComplete((rs, error) -> {
                        if (error != null) {
                            failure.compareAndSet(null, error);
                        }
                        done.incrementAndGet();
                        permits.release();
                    });
            if (++sent % 1_000_000 == 0) {
                log.info("bench-load: {} rows sent ({} rows/s)", sent, sent * 1_000_000_000L / (System.nanoTime() - started));
            }
        }
        try {
            if (!permits.tryAcquire(inFlight, 60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("bench-load: writes still in flight after 60 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        if (failure.get() != null) {
            throw new IllegalStateException("bench-load failed after " + done.get() + " rows: " + failure.get().getMessage(), failure.get());
        }
        return done.get();
    }
}
