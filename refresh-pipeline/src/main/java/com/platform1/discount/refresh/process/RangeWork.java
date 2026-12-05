package com.platform1.discount.refresh.process;

/** Processes the users with {@code startKey <= user_id < endKey} (null = unbounded). {@link RangeProcessor} is the real one. */
@FunctionalInterface
public interface RangeWork {

    /** @param guard runs first in every write-batch transaction; it throws to stop the range (that batch rolls back) */
    RangeResult process(String startKey, String endKey, BatchGuard guard);

    default RangeResult process(String startKey, String endKey) {
        return process(startKey, endKey, BatchGuard.NONE);
    }
}
