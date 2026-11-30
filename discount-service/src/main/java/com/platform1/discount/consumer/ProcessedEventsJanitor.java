package com.platform1.discount.consumer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Keeps {@code processed_events} (the consumer's dedupe table) bounded: every {@code purge-interval} it deletes the IDs
 * older than {@code dedupe-retention}, which is longer than the topic's retention (checked at start), so an ID is only
 * forgotten once Kafka can no longer redeliver its event. Before this the table grew forever (Phase 4 open issue).
 *
 * <p>Each statement deletes at most {@code purge-batch} rows, oldest first (index V10), in its own short transaction,
 * and only the instance that wins a transaction-scoped advisory lock deletes anything, so N instances do the work
 * once, and no long lock blocks the consumer's inserts. Metric: {@code entitlement.dedupe.purged}.
 */
@Component
public class ProcessedEventsJanitor implements SmartLifecycle {

    /** Advisory lock key: one purger at a time across instances. */
    static final long LOCK_KEY = 0x5052_4F43_4556_5453L;   // "PROCEVTS"
    static final String PURGE = """
            WITH lock AS (SELECT pg_try_advisory_xact_lock(:lock) AS got),
                 victims AS (SELECT e.event_id FROM processed_events e, lock
                              WHERE lock.got AND e.processed_at < :cutoff ORDER BY e.processed_at LIMIT :batch)
            DELETE FROM processed_events p USING victims v WHERE p.event_id = v.event_id
            """;
    private static final Logger log = LoggerFactory.getLogger(ProcessedEventsJanitor.class);

    private final JdbcClient jdbc;
    private final EventsProperties props;
    private final Clock clock;
    private final Counter purged;
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    public ProcessedEventsJanitor(JdbcClient jdbc, EventsProperties props, Clock clock, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.props = props;
        this.clock = clock;
        this.purged = Counter.builder("entitlement.dedupe.purged")
                .description("processed_events rows deleted after dedupe-retention").register(metrics);
    }

    /** Deletes every expired ID, batch by batch; returns the number deleted. Public for tests and operators. */
    public long purgeOnce() {
        Instant cutoff = clock.instant().minus(props.dedupeRetention());
        long total = 0;
        for (int n = props.purgeBatch(); n == props.purgeBatch(); total += n) {
            n = jdbc.sql(PURGE).param("lock", LOCK_KEY).param("cutoff", java.sql.Timestamp.from(cutoff))
                    .param("batch", props.purgeBatch()).update();
            purged.increment(n);
        }
        if (total > 0) {
            log.info("purged {} processed_events rows older than {} (dedupe-retention {})", total, cutoff, props.dedupeRetention());
        }
        return total;
    }

    @Override
    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "processed-events-janitor");
            t.setDaemon(true);
            return t;
        });
        long every = props.purgeInterval().toMillis();
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                purgeOnce();
            } catch (RuntimeException e) {   // an escaping exception would cancel every later run
                log.warn("processed_events purge failed (next in {} ms): {}", every, e.getMessage());
            }
        }, every, every, TimeUnit.MILLISECONDS);
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        scheduler.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
