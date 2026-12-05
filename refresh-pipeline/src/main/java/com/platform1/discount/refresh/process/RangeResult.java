package com.platform1.discount.refresh.process;

/**
 * What processing one key range did and cost.
 *
 * @param writeNanos time inside the write transactions (strategy check, upserts, commit)
 * @param totalNanos the whole range: connections, the streaming read, the fold, the writes
 */
public record RangeResult(long users, long orders, long written, long skippedNewer, long writeNanos, long totalNanos) {

    public long totalMicros() {
        return totalNanos / 1_000;
    }

    public long readNanos() {
        return totalNanos - writeNanos;
    }
}
