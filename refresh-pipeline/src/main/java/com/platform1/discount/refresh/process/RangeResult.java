package com.platform1.discount.refresh.process;

/**
 * What processing one key range did and cost.
 *
 * @param written    rows inserted or changed (and stamped with the cycle)
 * @param skipped    rows left as they were: already equal, newer than the history, or changed by a later cycle
 * @param writeNanos time inside the write transactions (guard, strategy check, upserts, commit)
 * @param totalNanos the whole range: connections, the streaming read, the fold, the writes
 */
public record RangeResult(long users, long orders, long written, long skipped, long writeNanos, long totalNanos) {

    public long totalMicros() {
        return totalNanos / 1_000;
    }

    public long readNanos() {
        return totalNanos - writeNanos;
    }
}
