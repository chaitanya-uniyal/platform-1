package com.platform1.discount.migration.seed;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code seed.*} configuration (defaults in application.yml). Validated by {@link PopulationParameters} when the
 * command starts, before any data is touched.
 *
 * @param asOf    optional; when absent, the start of the current UTC day (so a re-run on the same day is identical)
 * @param replace delete and rewrite an existing synthetic population
 */
@ConfigurationProperties("seed")
public record SeedProperties(
        int users,
        double exponent,
        double meanOrders,
        double cancelProbability,
        int historyDays,
        long randomSeed,
        Instant asOf,
        boolean replace) {

    public PopulationParameters toParameters(Clock clock) {
        Instant effectiveAsOf = asOf != null ? asOf : clock.instant().truncatedTo(ChronoUnit.DAYS);
        return new PopulationParameters(users, exponent, meanOrders, cancelProbability, historyDays, randomSeed, effectiveAsOf);
    }
}
