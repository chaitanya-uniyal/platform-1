package com.platform1.discount.experiment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param refreshAfter how long a served experiment definition may be stale (same trade-off as the rule cache) */
@ConfigurationProperties(prefix = "experiments")
public record ExperimentProperties(Duration refreshAfter) {

    public ExperimentProperties {
        refreshAfter = refreshAfter == null ? Duration.ofSeconds(30) : refreshAfter;
        if (refreshAfter.isZero() || refreshAfter.isNegative()) {
            throw new IllegalArgumentException("experiments.refresh-after must be positive");
        }
    }
}
