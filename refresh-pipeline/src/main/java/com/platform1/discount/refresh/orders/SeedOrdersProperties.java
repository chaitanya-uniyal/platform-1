package com.platform1.discount.refresh.orders;

import com.platform1.discount.migration.seed.PopulationParameters;
import java.time.Instant;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code seed.*}: the SYNTHETIC population whose order history {@code seed-orders} writes. The same keys and meaning
 * as migration-toolkit's {@code seed.*}, because they must name the population the toolkit seeded.
 *
 * @param asOf    required, no default: the order history must match an existing population, and "today" (the
 *                toolkit's default) is almost never the day it was seeded
 * @param replace replace an existing order history
 */
@ConfigurationProperties("seed")
public record SeedOrdersProperties(
        int users,
        double exponent,
        double meanOrders,
        double cancelProbability,
        int historyDays,
        long randomSeed,
        Instant asOf,
        boolean replace) {

    /** @throws IllegalArgumentException if as-of is missing or a value is out of range */
    public PopulationParameters toParameters() {
        if (asOf == null) {
            throw new IllegalArgumentException("seed.as-of is required: pass the as-of the toolkit's seed used, "
                    + "e.g. --seed.as-of=2026-11-30T00:00:00Z");
        }
        return new PopulationParameters(users, exponent, meanOrders, cancelProbability, historyDays, randomSeed, asOf);
    }
}
