package com.platform1.discount.migration.backfill;

import com.platform1.discount.migration.backfill.CheckpointStore.Checkpoint;
import com.platform1.discount.migration.backfill.CheckpointStore.Position;
import com.platform1.discount.migration.backfill.CheckpointStore.Status;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.EntitlementWriter;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Copies every PostgreSQL entitlement to ScyllaDB, page by page, resumable:
 * <pre>
 *   claim the job -> loop { read page after last_key -> rate limit -> write all rows (retry the page on failure)
 *                           -> checkpoint (last_key, count) }   until an empty page (DONE) or a stop request
 * </pre>
 * The checkpoint is written only AFTER the page's writes were acknowledged: at-least-once delivery, made harmless by
 * idempotent writes (USING TIMESTAMP = version: a replay rewrites the same cells with the same timestamp, and an old
 * copy never beats a newer write).
 *
 * <p><b>Acknowledged is not durable</b> (I2 Phase 8, drill 1). ScyllaDB acknowledges a write once it is in memory and
 * in the commit log's buffer; with {@code commitlog_sync: periodic} the buffer reaches disk every 10 s. Killed in
 * between, it lost 46 acknowledged writes while the checkpoint after them survived, and a resume from that checkpoint
 * left a gap. So every checkpoint also carries a SAFE position: the newest checkpointed position at least
 * {@code durabilityWindow} old (the store's sync period plus a margin). A resume starts from the safe position and
 * re-copies at most a window's worth of pages; DONE is written only once the last page is that old. A window of 0 is
 * the old behaviour, right only for a store that syncs before it acknowledges ({@code commitlog_sync: batch}).
 */
public final class BackfillJob {

    /** Test seam: called after a page is written and before its checkpoint (where a crash hurts most). */
    @FunctionalInterface
    public interface PageListener {
        void pageWritten(long page, List<EntitlementRow> rows);
    }

    public record Settings(String jobId, int pageSize, int maxAttempts, Duration retryBackoff, int progressEveryPages,
                           Duration durabilityWindow) {
        public Settings {
            if (jobId == null || jobId.isBlank() || pageSize < 1 || maxAttempts < 1 || retryBackoff.isNegative()
                    || progressEveryPages < 1 || durabilityWindow == null || durabilityWindow.isNegative()) {
                throw new IllegalArgumentException("invalid backfill settings: jobId=" + jobId + " pageSize=" + pageSize
                        + " maxAttempts=" + maxAttempts + " retryBackoff=" + retryBackoff + " durabilityWindow=" + durabilityWindow);
            }
        }
    }

    /** A checkpointed position and when its page was acknowledged. */
    private record Mark(long atNanos, Position position) {
    }

    public enum Outcome { DONE, ALREADY_DONE, STOPPED }

    public record Report(Outcome outcome, String lastKey, long rowsCopiedTotal, long pagesTotal, long rowsThisRun,
                         long pagesThisRun, long pageRetries, Duration elapsed) {
        public long rowsPerSecond() {
            return rowsThisRun * 1000 / Math.max(1, elapsed.toMillis());
        }
    }

    private static final Logger log = LoggerFactory.getLogger(BackfillJob.class);

    private final SourcePager source;
    private final EntitlementWriter target;
    private final CheckpointStore checkpoints;
    private final RateLimiter limiter;
    private final Settings settings;
    private final PageListener listener;
    private final LongSupplier nanoTime;
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile boolean stopRequested;

    public BackfillJob(SourcePager source, EntitlementWriter target, CheckpointStore checkpoints, RateLimiter limiter,
                       Settings settings, PageListener listener) {
        this(source, target, checkpoints, limiter, settings, listener, System::nanoTime);
    }

    /** Test seam: {@code nanoTime} decides when a position is old enough to be safe. */
    BackfillJob(SourcePager source, EntitlementWriter target, CheckpointStore checkpoints, RateLimiter limiter,
                Settings settings, PageListener listener, LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.source = source;
        this.target = target;
        this.checkpoints = checkpoints;
        this.limiter = limiter;
        this.settings = settings;
        this.listener = listener;
    }

    /** Asks the loop to stop after the current page's checkpoint (graceful shutdown); safe from any thread. */
    public void requestStop() {
        stopRequested = true;
    }

    /** Waits until {@link #run} has returned or thrown. */
    public boolean awaitFinished(Duration timeout) throws InterruptedException {
        return finished.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    public Report run(String runId) {
        try {
            return loop(runId);
        } finally {
            finished.countDown();
        }
    }

    private Report loop(String runId) {
        long started = System.nanoTime();
        Checkpoint cp = checkpoints.claim(settings.jobId(), runId);
        if (cp.status() == Status.DONE) {
            log.info("backfill {} is already DONE ({} rows, last key '{}'); nothing to do", settings.jobId(), cp.rowsCopied(), cp.lastKey());
            return new Report(Outcome.ALREADY_DONE, cp.lastKey(), cp.rowsCopied(), cp.pages(), 0, 0, 0, elapsed(started));
        }
        Position safe = cp.resumeFrom();
        log.info("backfill {} starting after key '{}' ({} rows and {} pages already copied and durable; the last checkpoint "
                        + "was '{}' at {} rows: the {} rows after the safe point are copied again)", settings.jobId(), safe.key(),
                safe.rows(), safe.pages(), cp.lastKey(), cp.rowsCopied(), cp.rowsCopied() - safe.rows());
        Position last = safe;
        Deque<Mark> notYetSafe = new ArrayDeque<>();
        long window = settings.durabilityWindow().toNanos();
        long rowsThisRun = 0;
        long pagesThisRun = 0;
        long retries = 0;
        while (!stopRequested) {
            List<EntitlementRow> rows = source.page(last.key(), settings.pageSize());
            if (rows.isEmpty()) {
                awaitDurable(notYetSafe, window);
                checkpoints.save(settings.jobId(), runId, last, last, Status.DONE);
                log.info("backfill {} DONE: {} rows in {} pages, last key '{}'", settings.jobId(), last.rows(), last.pages(), last.key());
                return new Report(Outcome.DONE, last.key(), last.rows(), last.pages(), rowsThisRun, pagesThisRun, retries,
                        elapsed(started));
            }
            limiter.acquire(rows.size());
            retries += writeWithRetries(rows);
            listener.pageWritten(last.pages() + 1, rows);
            long now = nanoTime.getAsLong();
            last = new Position(rows.get(rows.size() - 1).userId(), last.rows() + rows.size(), last.pages() + 1);
            notYetSafe.addLast(new Mark(now, last));
            while (!notYetSafe.isEmpty() && now - notYetSafe.peekFirst().atNanos() >= window) {
                safe = notYetSafe.removeFirst().position();
            }
            rowsThisRun += rows.size();
            pagesThisRun++;
            checkpoints.save(settings.jobId(), runId, last, safe, Status.RUNNING);
            if (pagesThisRun % settings.progressEveryPages() == 0) {
                log.info("backfill {}: {} rows copied ({} this run, {} rows/s), last key '{}', safe key '{}'", settings.jobId(),
                        last.rows(), rowsThisRun, rowsThisRun * 1_000_000_000L / Math.max(1, System.nanoTime() - started),
                        last.key(), safe.key());
            }
        }
        log.info("backfill {} STOPPED on request after key '{}' ({} rows copied; a re-run resumes after '{}')", settings.jobId(),
                last.key(), last.rows(), safe.key());
        return new Report(Outcome.STOPPED, last.key(), last.rows(), last.pages(), rowsThisRun, pagesThisRun, retries,
                elapsed(started));
    }

    /** Before DONE: wait until the newest page is a durability window old, so DONE never covers an unsynced write. */
    private void awaitDurable(Deque<Mark> notYetSafe, long window) {
        if (notYetSafe.isEmpty()) {
            return;
        }
        long wait = window - (nanoTime.getAsLong() - notYetSafe.peekLast().atNanos());
        if (wait > 0) {
            log.info("backfill {}: every page copied; waiting {} ms until the last one is durable before marking DONE",
                    settings.jobId(), wait / 1_000_000);
            LockSupport.parkNanos(wait);
        }
    }

    /** Writes all rows of a page concurrently; on any failure, rewrites the whole page (idempotent). Returns the retries. */
    private int writeWithRetries(List<EntitlementRow> rows) {
        for (int attempt = 1; ; attempt++) {
            try {
                CompletableFuture.allOf(rows.stream()
                        .map(r -> target.upsertAsync(r).toCompletableFuture())
                        .toArray(CompletableFuture[]::new)).join();
                return attempt - 1;
            } catch (RuntimeException e) {
                if (attempt >= settings.maxAttempts()) {
                    throw new IllegalStateException("page ending at '" + rows.get(rows.size() - 1).userId()
                            + "' failed " + attempt + " times; the checkpoint is before it, so a re-run resumes here", e);
                }
                long backoff = settings.retryBackoff().toNanos() << (attempt - 1);   // 1x, 2x, 4x ...
                log.warn("page write failed (attempt {} of {}), retrying in {} ms: {}", attempt, settings.maxAttempts(),
                        backoff / 1_000_000, e.getMessage());
                LockSupport.parkNanos(backoff);
            }
        }
    }

    private static Duration elapsed(long started) {
        return Duration.ofNanos(System.nanoTime() - started);
    }
}
