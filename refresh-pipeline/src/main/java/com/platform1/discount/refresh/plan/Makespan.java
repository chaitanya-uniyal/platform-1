package com.platform1.discount.refresh.plan;

import java.util.Arrays;
import java.util.PriorityQueue;

/**
 * How long W workers would take for given shard durations, by LPT (longest processing time first, each shard to the
 * least-loaded worker): a standard greedy, within 4/3 of the best possible schedule. A SIMULATION from measured shard
 * times, not a measurement of workers (Phase 3 measures those). It can never beat max(longest shard, total / W).
 */
public final class Makespan {

    private Makespan() {
    }

    public static double lpt(double[] durations, int workers) {
        if (workers < 1) {
            throw new IllegalArgumentException("workers must be >= 1, was " + workers);
        }
        double[] sorted = durations.clone();
        Arrays.sort(sorted);
        PriorityQueue<double[]> load = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        for (int i = 0; i < workers; i++) {
            load.add(new double[] {0});
        }
        for (int i = sorted.length - 1; i >= 0; i--) {
            double[] least = load.poll();
            least[0] += sorted[i];
            load.add(least);
        }
        double max = 0;
        for (double[] l : load) {
            max = Math.max(max, l[0]);
        }
        return max;
    }

    /** The bound no schedule can beat: the longest shard, or the total spread perfectly over W workers. */
    public static double lowerBound(double[] durations, int workers) {
        double total = 0;
        double max = 0;
        for (double d : durations) {
            total += d;
            max = Math.max(max, d);
        }
        return Math.max(max, total / workers);
    }
}
