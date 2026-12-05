package com.platform1.discount.refresh.plan;

import java.util.List;
import java.util.function.ToDoubleFunction;

/**
 * The spread of a value over the shards of a plan: smallest, median, largest and largest / median. The ratio is the
 * quality of a plan: 1.0 means every shard costs the same; with W workers the cycle cannot end before the largest.
 */
public record PlanSummary(int shards, double min, double median, double max) {

    public static <T> PlanSummary of(List<T> items, ToDoubleFunction<T> value) {
        double[] v = items.stream().mapToDouble(value).sorted().toArray();
        if (v.length == 0) {
            throw new IllegalArgumentException("no shards");
        }
        return new PlanSummary(v.length, v[0], v[(v.length - 1) / 2], v[v.length - 1]);
    }

    public double maxOverMedian() {
        return median > 0 ? max / median : Double.POSITIVE_INFINITY;
    }

    /** The total of all values; with the largest, the two lower bounds on a W-worker run: max and total / W. */
    public static <T> double total(List<T> items, ToDoubleFunction<T> value) {
        return items.stream().mapToDouble(value).sum();
    }

    @Override
    public String toString() {
        return String.format("shards=%d min=%.0f median=%.0f max=%.0f max/median=%.2f", shards, min, median, max,
                maxOverMedian());
    }
}
