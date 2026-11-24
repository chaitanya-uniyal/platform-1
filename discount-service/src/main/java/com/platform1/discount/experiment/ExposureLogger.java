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
 *       ({@code result=dropped}) instead of blocking the request; the pair is forgotten so a later request
 *       retries it.</li>
 *   <li>A background writer drains the queue in batches with {@code INSERT ... ON CONFLICT DO NOTHING}. The primary
 *       key is the real deduplication across instances and restarts ({@code result=logged} or
 *       {@code already_logged}). If a batch fails, its pairs are forgotten so the users' next requests re-record them
 *       ({@code result=failed}); a data error falls back to row-by-row so one bad row cannot sink a batch.</li>
 * </ol>
 *
 * <p>What can be lost: exposures still queued when the process is killed (SIGKILL, crash), and exposures of users who
 * never return after a failed write or a full queue. None of these depends on the variant, so they shrink the sample
 * without biasing it; the sample-ratio-mismatch check would show it if that assumption broke.
 */
@Component
public class ExposureLogger implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ExposureLogger.class);

    /**
     * Stops AFTER the web server has finished in-flight requests (they may still record exposures) and before the
     * DataSource is closed (beans are destroyed only after every lifecycle has stopped). Higher phases stop first.
     */
    static final int PHASE = WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE - 2048;

    private final ExposureRepository repository;
    private final ExperimentProperties.Exposure props;
    private final Cache<String, Boolean> seen;
    private final BlockingQueue<Exposure> queue;
    private final Counter duplicate, dropped, logged, alreadyLogged, failed;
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
        this.failed = counter(metrics, "failed");
        Gauge.builder("experiment.exposures.queued", queue, BlockingQueue::size).register(metrics);
    }

    private static Counter counter(MeterRegistry metrics, String result) {
        return Counter.builder("experiment.exposures").tag("result", result).register(metrics);
    }

    /** Never blocks and never throws for a full queue; safe to call on every request. */
    public void record(Exposure exposure) {
        String key = exposure.dedupeKey();
        if (seen.asMap().putIfAbsent(key, Boolean.TRUE) != null) {
            duplicate.increment();
            return;
        }
        if (!queue.offer(exposure)) {
            seen.invalidate(key);
            dropped.increment();
        }
    }

    /** Writes everything queued so far. Used by the background writer, at shutdown, and by tests and tools. */
    public synchronized void flush() {
        List<Exposure> batch = new ArrayList<>(props.batchSize());
        while (queue.drainTo(batch, props.batchSize()) > 0) {
            write(batch);
            batch.clear();
        }
    }

    private void write(List<Exposure> batch) {
        try {
            int inserted = repository.insertIgnoringDuplicates(batch);
            logged.increment(inserted);
            alreadyLogged.increment(batch.size() - inserted);
        } catch (DataIntegrityViolationException e) {
            // A data problem (for example an experiment deleted while its exposures were queued) is specific to some
            // rows: isolate them. Connection problems are not retried row by row, which would multiply the timeouts.
            batch.forEach(one -> {
                try {
                    int inserted = repository.insertIgnoringDuplicates(List.of(one));
                    logged.increment(inserted);
                    alreadyLogged.increment(1 - inserted);
                } catch (RuntimeException rowFailure) {
                    failed(List.of(one), rowFailure);
                }
            });
        } catch (RuntimeException e) {
            failed(batch, e);
        }
    }

    private void failed(List<Exposure> batch, RuntimeException e) {
        batch.forEach(x -> seen.invalidate(x.dedupeKey()));
        failed.increment(batch.size());
        log.warn("Could not write {} exposures; each is re-recorded on that user's next request", batch.size(), e);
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

    @Override
    public void stop() {
        ScheduledExecutorService executor = writer;
        writer = null;
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(props.shutdownTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        flushSafely();   // whatever the last requests recorded
        if (!queue.isEmpty()) {
            log.warn("{} exposures were not written before shutdown", queue.size());
        }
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
