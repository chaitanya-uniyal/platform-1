package com.platform1.discount.refresh.worker;

import com.platform1.discount.refresh.process.RangeResult;

/** What a {@link Worker} reports as it goes (I3a Phase 8: the work command's metrics). Called from worker threads. */
public interface WorkerEvents {

    WorkerEvents NONE = new WorkerEvents() {
    };

    /** A shard this worker processed and completed (its lease still held). */
    default void shardCompleted(RangeResult result) {
    }

    /** A lease lost mid-shard or before completion: another worker owns the shard now. */
    default void leaseLost() {
    }

    /** A failed attempt recorded against a shard; {@code newState} is PENDING (retried) or FAILED. */
    default void shardFailed(String newState) {
    }

    /** The store became unavailable (a restart, a failover); the worker waits it out, recording nothing. */
    default void storeOutage() {
    }
}
