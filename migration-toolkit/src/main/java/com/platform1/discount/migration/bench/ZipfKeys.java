package com.platform1.discount.migration.bench;

import com.platform1.discount.migration.seed.SyntheticPopulation;
import java.util.Arrays;

/**
 * Draws a user rank with probability {@link SyntheticPopulation#weight(int)} (Zipf), by inverting the cumulative
 * distribution: one array of N doubles (40 MB for 5,000,000 users, built once) and a binary search per draw. Exact,
 * and simple to check against the model.
 */
public final class ZipfKeys {

    private final double[] cumulative;

    public ZipfKeys(SyntheticPopulation population) {
        cumulative = new double[population.size()];
        double sum = 0;
        for (int rank = 1; rank <= cumulative.length; rank++) {
            sum += population.weight(rank);
            cumulative[rank - 1] = sum;
        }
        cumulative[cumulative.length - 1] = Double.MAX_VALUE;   // rounding: u close to 1 must still find a rank
    }

    /** @param u uniform in [0, 1) */
    public int rank(double u) {
        int i = Arrays.binarySearch(cumulative, u);
        return (i >= 0 ? i + 1 : -i - 1) + 1;
    }
}
