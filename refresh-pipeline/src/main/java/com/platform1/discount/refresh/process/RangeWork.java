package com.platform1.discount.refresh.process;

/** Processes the users with {@code startKey <= user_id < endKey} (null = unbounded). {@link RangeProcessor} is the real one. */
@FunctionalInterface
public interface RangeWork {

    RangeResult process(String startKey, String endKey);
}
