package com.platform1.discount.refresh.worker;

/**
 * A shard this worker holds. {@code epoch} is the shard's claim counter at the moment of the claim: the fencing token.
 * Every renewal and the completion name it, so a worker whose lease was taken over (the epoch moved on) is refused.
 */
public record ShardLease(long cycleId, int shardNo, String startKey, String endKey, long epoch, String owner) {
}
