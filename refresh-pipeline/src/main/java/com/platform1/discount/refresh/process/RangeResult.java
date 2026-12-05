package com.platform1.discount.refresh.process;

/**
 * What processing one key range did and cost.
 *
 * @param written       rows inserted or changed (stamped with the cycle); in a dry run, those that would change
 * @param skipped       rows left as they were: already equal, newer than the history, or changed by a later cycle
 * @param writeNanos    time in the write batches: the current-row read, the throttle's wait, the guard, the strategy
 *                      check, the upserts and the commit
 * @param totalNanos    the whole range: connections, the streaming read, the fold, the writes
 * @param throttleNanos of {@code writeNanos}, the time spent waiting for the write throttle (Phase 6)
 */
public record RangeResult(long users, long orders, long written, long skipped, long writeNanos, long totalNanos,
                          long throttleNanos) {

    /** Unthrottled work (calibration, measure-plan). */
    public RangeResult(long users, long orders, long written, long skipped, long writeNanos, long totalNanos) {
        this(users, orders, written, skipped, writeNanos, totalNanos, 0);
    }

    public long totalMicros() {
        return totalNanos / 1_000;
    }

    public long readNanos() {
        return totalNanos - writeNanos;
    }
}
