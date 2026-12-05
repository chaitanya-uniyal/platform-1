package com.platform1.discount.refresh.process;

/** Processes the users of a key range. {@link RangeProcessor} is the real one. */
@FunctionalInterface
public interface RangeWork {

    /**
     * Processes the users with {@code startKey <= user_id < endKey} (null = unbounded), skipping those up to and
     * including {@code resumeAfter} (null = from the start): a resume from a checkpoint.
     *
     * @param guard runs first in every write-batch transaction; it throws to stop the range (that batch rolls back)
     */
    RangeResult process(String startKey, String resumeAfter, String endKey, BatchGuard guard);

    default RangeResult process(String startKey, String endKey) {
        return process(startKey, null, endKey, BatchGuard.NONE);
    }
}
