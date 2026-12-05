package com.platform1.discount.refresh.process;

/**
 * Paces the rows a {@link RangeProcessor} writes (Phase 6). Before a batch: {@link #acquire} the rows it is about to
 * write, which waits if the rate says so; after its commit: {@link #record} what the store took to write them, the
 * latency signal an adaptive throttle reacts to. One throttle is shared by all workers of a process.
 */
public interface WriteThrottle {

    /** No pacing (calibration and measure-plan measure the unthrottled cost; tests). */
    WriteThrottle NONE = new WriteThrottle() {
        @Override
        public long acquire(int rows) {
            return 0;
        }

        @Override
        public void record(int rows, long writeNanos) {
        }
    };

    /**
     * Called OUTSIDE any transaction, so a wait holds no lock and no lease row.
     *
     * @param rows the rows the next batch will write (>= 1)
     * @return the nanoseconds this call waited
     */
    long acquire(int rows);

    /**
     * @param rows       rows the batch sent to the store
     * @param writeNanos how long the store took for them: the upserts and the commit
     */
    void record(int rows, long writeNanos);
}
