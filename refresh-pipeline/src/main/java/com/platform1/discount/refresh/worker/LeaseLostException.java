package com.platform1.discount.refresh.worker;

/** This worker no longer holds the shard's lease (it expired, or another worker took the shard over). */
public class LeaseLostException extends RuntimeException {

    public LeaseLostException(ShardLease lease) {
        super("lease lost: cycle " + lease.cycleId() + " shard " + lease.shardNo() + " epoch " + lease.epoch()
                + " owner " + lease.owner());
    }
}
