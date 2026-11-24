package com.platform1.discount.experiment;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * Records one exposure per user per experiment without putting a database write on the evaluate path.
 *
 * <ol>
 *   <li>{@link #record} checks an in-JVM set of (experiment, user) pairs. A repeat page view is a memory lookup and
 *       nothing else ({@code result=duplicate}).</li>
 *   <li>A new pair goes into a bounded queue. If the queue is full, the exposure is dropped and counted
 *       ({@code result=dropped}) instead of blocking the request.</li>
 *   <li>A background writer drains the queue in batches with {@code INSERT ... ON CONFLICT DO NOTHING}. The primary
 *       key is the real deduplication across instances and restarts ({@code result=logged} or
 *       {@code already_logged}).</li>
 *   <li>If a batch fails (database down, timeout), the ORIGINAL exposures, with their original timestamps, go back on
 *       the queue and are retried on later runs ({@code result=retried}), up to {@code max-attempts}; then they are
 *       given up ({@code result=failed}). A data error (for example a foreign key) is retried row by row at once, so
 *       one bad row cannot sink a batch; such a row is given up immediately.</li>
 * </ol>
 *
 * <p>What can be lost, and what that means. Lost: exposures still queued when the process is killed (SIGKILL,
 * crash, shutdown deadline); exposures dropped by a full queue; exposures given up after the retries. All are
 * counted. A dropped or given-up pair is forgotten, so it is recorded again only if that user returns, with the later
 * timestamp. Whether a user returns can depend on the variant, so those losses are NOT guaranteed to be unbiased:
 * keep {@code dropped} and {@code failed} near zero, and rely on the SRM check to notice if they are not.
 */
@Component
public class ExposureLogger implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ExposureLogger.class);

    /**
     * Stops AFTER the web server has finished in-flight requests (they may still record exposures) and before the
     * DataSource is closed (beans are destroyed only after every lifecycle has stopped). Higher phases stop first.
     */
    static final int PHASE = WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE - 2048;

    /** An exposure waiting to be written, with the number of failed attempts so far. */
    private record Pending(Exposure exposure, int attempts) {}

    private final ExposureRepository repository;
    private final ExperimentProperties.Exposure props;
    private final Cache<String, Boolean> seen;
    private final BlockingQueue<Pending> queue;
    private final ReentrantLock writing = new ReentrantLock();
    private final Counter duplicate, dropped, logged, alreadyLogged, retried, failed;
    private volatile ScheduledExecutorService writer;

    public ExposureLogger(ExposureRepository repository, MeterRegistry metrics, ExperimentProperties properties) {
        this.repository = repository;
        this.props = properties.exposure();
        this.seen = Caffeine.newBuilder().maximumSize(props.dedupeMaxEntries()).expireAfterWrite(props.dedupeTtl())
                .build();
        this.queue = new ArrayBlockingQueue<>(props.queueCapacity());
        this.duplicate = counter(metrics, "duplicate");
        this.dropped = counter(metrics, "dropped");
        this.logged = counter(metrics, "logged");
        this.alreadyLogged = counter(metrics, "already_logged");
        this.retried = counter(metrics, "retried");
        this.failed = counter(metrics, "failed");
        Gauge.builder("experiment.exposures.queued", queue, BlockingQueue::size).register(metrics);
    }

    private static Counter counter(MeterRegistry metrics, String result) {
        return Counter.builder("experiment.exposures").tag("result", result).register(metrics);
    }

    /**
     * Never blocks and never throws for a full queue; safe to call on every request.
     *
     * @return true if this was a new (experiment, user) pair for this instance, false for a repeat or a drop
     */
    public boolean record(Exposure exposure) {
        String key = exposure.dedupeKey();
        if (seen.asMap().putIfAbsent(key, Boolean.TRUE) != null) {
            duplicate.increment();
            return false;
        }
        if (!queue.offer(new Pending(exposure, 0))) {
            seen.invalidate(key);
            dropped.increment();
            return false;
        }
        return true;
    }

    /** Writes what is queued now (waiting for a run in progress). Used by the writer, and by tests and tools. */
    public void flush() {
        writing.lock();
        try {
            drain(Long.MAX_VALUE);
        } finally {
            writing.unlock();
        }
    }

    /**
     * Drains at most the exposures queued when it starts, so re-queued failures wait for the next run instead of
     * being retried in a tight loop. A connection-level failure ends the run: the database is unhealthy, and the
     * remaining exposures stay queued.
     */
    private void drain(long deadlineNanos) {
        int budget = queue.size();
        List<Pending> batch = new ArrayList<>(props.batchSize());
        while (budget > 0 && System.nanoTime() < deadlineNanos) {
            int taken = queue.drainTo(batch, Math.min(props.batchSize(), budget));
            if (taken == 0) {
                return;
            }
            budget -= taken;
            boolean healthy = write(batch);
            batch.clear();
            if (!healthy) {
                return;
            }
        }
    }

    /** @return false if the database could not be reached (the batch was re-queued) */
    private boolean write(List<Pending> batch) {
        try {
            int inserted = repository.insertIgnoringDuplicates(exposures(batch));
            logged.increment(inserted);
            alreadyLogged.increment(batch.size() - inserted);
            return true;
        } catch (DataIntegrityViolationException e) {
            // Specific to some rows: isolate them. Connection problems are not retried row by row (N timeouts).
            for (Pending one : batch) {
                try {
                    int inserted = repository.insertIgnoringDuplicates(List.of(one.exposure()));
                    logged.increment(inserted);
                    alreadyLogged.increment(1 - inserted);
                } catch (DataIntegrityViolationException rowError) {
                    giveUp(one, rowError);
                } catch (RuntimeException rowFailure) {
                    requeue(one, rowFailure);
                }
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not write {} exposures; they stay queued for retry", batch.size(), e);
            batch.forEach(p -> requeue(p, e));
            return false;
        }
    }

    private void requeue(Pending p, RuntimeException cause) {
        Pending next = new Pending(p.exposure(), p.attempts() + 1);
        if (next.attempts() >= props.maxAttempts()) {
            giveUp(p, cause);
        } else if (queue.offer(next)) {
            retried.increment();
        } else {
            seen.invalidate(p.exposure().dedupeKey());
            dropped.increment();
        }
    }

    private void giveUp(Pending p, RuntimeException cause) {
        seen.invalidate(p.exposure().dedupeKey());
        failed.increment();
        log.warn("Giving up exposure experiment={} user={} after {} attempt(s): {}", p.exposure().experimentId(),
                p.exposure().userId(), p.attempts() + 1, cause.getMessage());
    }

    private static List<Exposure> exposures(List<Pending> batch) {
        return batch.stream().map(Pending::exposure).toList();
    }

    /** An exception escaping a scheduleWithFixedDelay task silently cancels every later run, so catch everything. */
    private void flushSafely() {
        try {
            flush();
        } catch (Throwable t) {
            log.error("Exposure writer failed; it will run again", t);
        }
    }

    @Override
    public void start() {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "exposure-writer");
            t.setDaemon(true);
            return t;
        });
        long interval = props.flushInterval().toMillis();
        executor.scheduleWithFixedDelay(this::flushSafely, interval, interval, TimeUnit.MILLISECONDS);
        writer = executor;
    }

    /**
     * Bounded by {@code shutdown-timeout} in total: wait for a run in progress, then flush what is left until the
     * deadline. One batch already being written can overrun the deadline by at most {@code write-timeout}. Whatever
     * is still queued at the deadline is logged as lost.
     */
    @Override
    public void stop() {
        ScheduledExecutorService executor = writer;
        writer = null;
        if (executor == null) {
            return;
        }
        long deadline = System.nanoTime() + props.shutdownTimeout().toNanos();
        executor.shutdown();
        try {
            if (!executor.awaitTermination(remaining(deadline), TimeUnit.NANOSECONDS)) {
                executor.shutdownNow();
            }
            if (writing.tryLock(remaining(deadline), TimeUnit.NANOSECONDS)) {
                try {
                    drain(deadline);
                } catch (RuntimeException e) {
                    log.error("Final exposure flush failed", e);
                } finally {
                    writing.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!queue.isEmpty()) {
            log.warn("{} exposures were not written before the shutdown deadline", queue.size());
        }
    }

    private static long remaining(long deadlineNanos) {
        return Math.max(0, deadlineNanos - System.nanoTime());
    }

    @Override
    public boolean isRunning() {
        return writer != null;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }
}
