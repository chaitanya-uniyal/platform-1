package com.platform1.discount.migration.seed;

import java.time.Instant;
import java.util.Objects;

/**
 * The knobs of the SYNTHETIC population. All of them are modelling choices, not measurements of a real marketplace
 * (HANDBOOK, Initiative 2 Phase 1).
 *
 * @param users             number of users, one entitlement row each
 * @param exponent          Zipf exponent s of activity: user of rank k is k^-s times as active as rank 1
 * @param meanOrders        orders placed per user, on average (at least 1: a row exists only after an order event)
 * @param cancelProbability share of placed orders that are cancelled (cancelled orders do not count)
 * @param historyDays       how far back activity goes from {@code asOf}
 * @param randomSeed        the same seed and asOf give the same population
 * @param asOf              "now" of the population: the latest possible activity time
 */
public record PopulationParameters(
        int users,
        double exponent,
        double meanOrders,
        double cancelProbability,
        int historyDays,
        long randomSeed,
        Instant asOf) {

    public PopulationParameters {
        if (users < 1) {
            throw new IllegalArgumentException("users must be >= 1, was " + users);
        }
        if (!(exponent > 0) || Double.isInfinite(exponent)) {
            throw new IllegalArgumentException("exponent must be > 0 and finite, was " + exponent);
        }
        if (!(meanOrders >= 1) || Double.isInfinite(meanOrders)) {
            throw new IllegalArgumentException("meanOrders must be >= 1 and finite, was " + meanOrders);
        }
        if (!(cancelProbability >= 0 && cancelProbability < 1)) {
            throw new IllegalArgumentException("cancelProbability must be in [0, 1), was " + cancelProbability);
        }
        if (historyDays < 1) {
            throw new IllegalArgumentException("historyDays must be >= 1, was " + historyDays);
        }
        Objects.requireNonNull(asOf, "asOf");
    }
}
