package com.platform1.discount.refresh.plan;

/**
 * The measured cost of processing users: {@code perRangeMicros + perUserMicros * users + perOrderMicros * orders}.
 * Measured by {@code calibrate} (least squares over sample ranges processed for real), stored in refresh.cost_models.
 */
public record CostModel(long modelId, double perRangeMicros, double perUserMicros, double perOrderMicros) {

    public CostModel {
        if (!(perUserMicros > 0) || !(perOrderMicros > 0) || Double.isInfinite(perUserMicros)
                || Double.isInfinite(perOrderMicros) || Double.isNaN(perRangeMicros)) {
            throw new IllegalArgumentException("per-user and per-order costs must be positive and finite: "
                    + perUserMicros + ", " + perOrderMicros);
        }
    }

    /** The estimated cost of one user with this many orders (the per-range part is paid once per shard, not per user). */
    public double userCost(long orders) {
        return perUserMicros + perOrderMicros * orders;
    }

    /**
     * The estimated cost of a range of users, never below 0. The per-range part is small against run-to-run noise and
     * a fit can make it negative (I3a Phase 2: +15,957 us in one calibration, -899 us in the next); an estimate below
     * zero means nothing and would break the shards table's CHECK for an empty range.
     */
    public double rangeCost(long users, long orders) {
        return Math.max(0, perRangeMicros + perUserMicros * users + perOrderMicros * orders);
    }
}
