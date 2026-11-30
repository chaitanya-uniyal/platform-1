package com.platform1.discount.migration.backfill;

import com.platform1.discount.migration.backfill.CheckpointStore.Checkpoint;
import com.platform1.discount.migration.backfill.CheckpointStore.Status;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.EntitlementWriter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Copies every PostgreSQL entitlement to ScyllaDB, page by page, resumable:
 * <pre>
 *   claim the job -> loop { read page after last_key -> rate limit -> write all rows (retry the page on failure)
 *                           -> checkpoint (last_key, count) }   until an empty page (DONE) or a stop request
 * </pre>
 * The checkpoint is written only AFTER the page's writes were acknowledged, so a crash anywhere replays at most the
 * one page whose checkpoint was not written: at-least-once delivery, made harmless by idempotent writes (USING
 * TIMESTAMP = version: a replay rewrites the same cells with the same timestamp, and an old copy never beats a newer
 * write). No gaps: a page's last key is recorded only after every row up to it is written.
 */
public final class BackfillJob {

    /** Test seam: called after a page is written and before its checkpoint (where a crash hurts most). */
    @FunctionalInterface
    public interface PageListener {
        void pageWritten(long page, List<EntitlementRow> rows);
    }

    public record Settings(String jobId, int pageSize, int maxAttempts, Duration retryBackoff, int progressEveryPages) {
        public Settings {
            if (jobId == null || jobId.isBlank() || pageSize < 1 || maxAttempts < 1 || retryBackoff.isNegative()
                    || progressEveryPages < 1) {
                throw new IllegalArgumentException("invalid backfill settings: jobId=" + jobId + " pageSize=" + pageSize
                        + " maxAttempts=" + maxAttempts + " retryBackoff=" + retryBackoff);
            }
        }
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
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile boolean stopRequested;

    public BackfillJob(SourcePager source, EntitlementWriter target, CheckpointStore checkpoints, RateLimiter limiter,
                       Settings settings, PageListener listener) {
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
        log.info("backfill {} starting after key '{}' ({} rows and {} pages already copied)",
                settings.jobId(), cp.lastKey(), cp.rowsCopied(), cp.pages());
        String last = cp.lastKey();
        long copied = cp.rowsCopied();
        long pages = cp.pages();
        long rowsThisRun = 0;
        long pagesThisRun = 0;
        long retries = 0;
        while (!stopRequested) {
            List<EntitlementRow> rows = source.page(last, settings.pageSize());
            if (rows.isEmpty()) {
                checkpoints.save(settings.jobId(), runId, last, copied, pages, Status.DONE);
                log.info("backfill {} DONE: {} rows in {} pages, last key '{}'", settings.jobId(), copied, pages, last);
                return new Report(Outcome.DONE, last, copied, pages, rowsThisRun, pagesThisRun, retries, elapsed(started));
            }
            limiter.acquire(rows.size());
            retries += writeWithRetries(rows);
            listener.pageWritten(pages + 1, rows);
            last = rows.get(rows.size() - 1).userId();
            copied += rows.size();
            pages++;
            rowsThisRun += rows.size();
            pagesThisRun++;
            checkpoints.save(settings.jobId(), runId, last, copied, pages, Status.RUNNING);
            if (pagesThisRun % settings.progressEveryPages() == 0) {
                log.info("backfill {}: {} rows copied ({} this run, {} rows/s), last key '{}'", settings.jobId(), copied,
                        rowsThisRun, rowsThisRun * 1_000_000_000L / Math.max(1, System.nanoTime() - started), last);
            }
        }
        log.info("backfill {} STOPPED on request after key '{}' ({} rows copied); run it again to resume", settings.jobId(), last, copied);
        return new Report(Outcome.STOPPED, last, copied, pages, rowsThisRun, pagesThisRun, retries, elapsed(started));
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
