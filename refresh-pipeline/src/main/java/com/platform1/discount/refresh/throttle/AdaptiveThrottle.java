package com.platform1.discount.refresh.throttle;

import com.platform1.discount.refresh.process.WriteThrottle;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The workers' write pace: a {@link TokenBucket} caps rows written per second, and its rate follows the store's write
 * latency by AIMD (additive increase, multiplicative decrease, as in TCP congestion control):
 * <pre>
 *   every window (adjust-every) with at least min-sample-rows rows written:
 *     latency = time the store took for the window's upserts and commits / rows written   (µs per row)
 *     latency &gt; target in cut-after-windows windows in a row  →  rate = max(floor, rate × decrease-factor)
 *     latency &gt; target, fewer windows in a row so far        →  hold
 *     otherwise                                                →  rate = min(cap, rate + increase-rows-per-second)
 *   fewer rows: no decision (too little evidence), and the run of slow windows is not broken
 * </pre>
 * The run of windows matters (Phase 6, first experiment): on a healthy store single one-second windows reach 3x the
 * target (a commit that waits on a flush) without readers noticing; cutting on each of them made a cycle 19% longer
 * for nothing.
 * The rate starts at the cap: the cap is what the operator accepts on a healthy store, and the first window
 * (adjust-every) cuts it if the store is not healthy. One instance per process, shared by its workers.
 *
 * <p>Logs every cut and, every 10 windows, the rate and what the store took; {@link #summary()} goes into the RESULT
 * line.
 */
public final class AdaptiveThrottle implements WriteThrottle {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveThrottle.class);
    private static final int WINDOWS_PER_STATUS = 10;

    /** What the throttle did over the run. */
    public record Summary(int finalRowsPerSecond, int lowestRowsPerSecond, int decreases, long waitedNanos) {
    }

    private final ThrottleProperties properties;
    private final TokenBucket bucket;
    private final LongSupplier clock;
    private final long windowNanos;

    private double rate;
    private double lowest;
    private int decreases;
    private int slowWindows;
    private long waitedNanos;
    private long windowStart;
    private long windowRows;
    private long windowWriteNanos;
    private int windows;
    private long statusRows;
    private long statusWriteNanos;
    private long statusWaitedNanos;

    public AdaptiveThrottle(ThrottleProperties properties) {
        this(properties, new TokenBucket(properties.maxRowsPerSecond()), System::nanoTime);
    }

    AdaptiveThrottle(ThrottleProperties properties, TokenBucket bucket, LongSupplier clock) {
        this.properties = properties;
        this.bucket = bucket;
        this.clock = clock;
        this.windowNanos = properties.adjustEvery().toNanos();
        this.rate = properties.maxRowsPerSecond();
        this.lowest = rate;
        this.windowStart = clock.getAsLong();
        bucket.setRate(rate);
    }

    @Override
    public long acquire(int rows) {
        long waited = bucket.acquire(rows);
        synchronized (this) {
            waitedNanos += waited;
            statusWaitedNanos += waited;
        }
        return waited;
    }

    @Override
    public synchronized void record(int rows, long writeNanos) {
        windowRows += rows;
        windowWriteNanos += writeNanos;
        long now = clock.getAsLong();
        if (now - windowStart >= windowNanos) {
            decide();
            windowStart = now;
            windowRows = 0;
            windowWriteNanos = 0;
        }
    }

    /** One decision for the window that just closed. */
    private void decide() {
        statusRows += windowRows;
        statusWriteNanos += windowWriteNanos;
        if (windowRows > 0 && log.isDebugEnabled()) {
            log.debug("throttle window: rate {} rows/s, {} rows written at {} us/row", (int) rate, windowRows,
                    String.format("%.1f", windowWriteNanos / 1_000.0 / windowRows));
        }
        if (properties.adaptive() && windowRows >= properties.minSampleRows()) {
            double micros = windowWriteNanos / 1_000.0 / windowRows;
            if (micros <= properties.targetMicrosPerRow()) {
                slowWindows = 0;
                if (rate < properties.maxRowsPerSecond()) {
                    setRate(Math.min(properties.maxRowsPerSecond(), rate + properties.increaseRowsPerSecond()));
                }
            } else if (++slowWindows >= properties.cutAfterWindows()) {
                slowWindows = 0;
                double cut = Math.max(properties.minRowsPerSecond(), rate * properties.decreaseFactor());
                if (cut < rate) {
                    log.info("throttle cut {} -> {} rows/s: {} windows in a row above {} us/row, the last {} rows at "
                                    + "{} us/row", (int) rate, (int) cut, properties.cutAfterWindows(),
                            properties.targetMicrosPerRow(), windowRows, String.format("%.1f", micros));
                    setRate(cut);
                    decreases++;
                }
            }
        }
        if (++windows % WINDOWS_PER_STATUS == 0) {
            log.info("throttle status: rate {} rows/s; last {} windows: {} rows written at {} us/row, waited {} ms "
                            + "(all workers)", (int) rate, WINDOWS_PER_STATUS, statusRows,
                    statusRows == 0 ? "-" : String.format("%.1f", statusWriteNanos / 1_000.0 / statusRows),
                    statusWaitedNanos / 1_000_000);
            statusRows = 0;
            statusWriteNanos = 0;
            statusWaitedNanos = 0;
        }
    }

    private void setRate(double newRate) {
        rate = newRate;
        lowest = Math.min(lowest, newRate);
        bucket.setRate(newRate);
    }

    public synchronized double rate() {
        return rate;
    }

    public synchronized Summary summary() {
        return new Summary((int) rate, (int) lowest, decreases, waitedNanos);
    }
}
