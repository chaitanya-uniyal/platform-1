package com.platform1.discount.refresh.plan;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Cuts the key space into contiguous shards of roughly equal work, from users streamed in key order.
 *
 * <p>Each user has a weight: its estimated cost ({@link PlanStrategy#COST}) or 1 ({@link PlanStrategy#EQUAL_USERS}).
 * A shard is closed BEFORE a user whose weight would push it over the target, so no shard exceeds the target unless a
 * single user alone does: a user is never split (its entitlement is one fold over all its orders), so such a user
 * gets a shard of its own. That shard's cost is a floor under the whole cycle's duration, whatever the worker count.
 *
 * <p>Boundaries are user IDs taken from the stream, never compared in Java: the first shard starts below every key
 * (null), each later shard starts at its first user, each shard ends where the next one starts, and the last ends
 * above every key (null). The shards therefore cover every possible key with no gap and no overlap, including users
 * who appear after planning. Pure: no I/O, one pass, memory per shard, not per user.
 */
public final class ShardPlanner {

    private ShardPlanner() {
    }

    /**
     * @param users  every user, in the database's key order (as the shards will later be scanned)
     * @param target the largest weight a shard may reach: microseconds (COST) or users (EQUAL_USERS)
     */
    public static List<ShardSpec> plan(Iterator<UserCost> users, CostModel model, PlanStrategy strategy, double target) {
        if (!(target > 0) || Double.isInfinite(target)) {
            throw new IllegalArgumentException("target must be positive and finite, was " + target);
        }
        List<ShardSpec> shards = new ArrayList<>();
        String start = null;
        long shardUsers = 0;
        long shardOrders = 0;
        double weight = 0;
        while (users.hasNext()) {
            UserCost u = users.next();
            double w = strategy == PlanStrategy.COST ? model.userCost(u.orders()) : 1;
            if (shardUsers > 0 && weight + w > target) {
                shards.add(new ShardSpec(shards.size() + 1, start, u.userId(), shardUsers, shardOrders,
                        model.rangeCost(shardUsers, shardOrders)));
                start = u.userId();
                shardUsers = 0;
                shardOrders = 0;
                weight = 0;
            }
            shardUsers++;
            shardOrders += u.orders();
            weight += w;
        }
        // The last shard ends above every key; with no users at all it is the one shard covering everything.
        shards.add(new ShardSpec(shards.size() + 1, start, null, shardUsers, shardOrders,
                model.rangeCost(shardUsers, shardOrders)));
        return List.copyOf(shards);
    }

    /** The target that gives about {@code shards} shards: the total weight divided by the shard count. */
    public static double targetFor(PlanStrategy strategy, CostModel model, long users, long orders, int shards) {
        if (shards < 1) {
            throw new IllegalArgumentException("shards must be >= 1, was " + shards);
        }
        double total = strategy == PlanStrategy.COST
                ? model.perUserMicros() * users + model.perOrderMicros() * orders
                : users;
        return Math.max(total / shards, Double.MIN_NORMAL);
    }
}
