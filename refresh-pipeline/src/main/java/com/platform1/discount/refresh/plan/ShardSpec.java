package com.platform1.discount.refresh.plan;

/**
 * One planned shard: the users with {@code startKey <= user_id < endKey} (null = unbounded on that side).
 *
 * @param estCostMicros the cost model's estimate for the shard, the per-range part included
 */
public record ShardSpec(int shardNo, String startKey, String endKey, long users, long orders, double estCostMicros) {
}
