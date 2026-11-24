package com.platform1.discount.experiment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param refreshAfter how long a served experiment definition may be stale (same trade-off as the rule cache)
 * @param exposure     the asynchronous exposure log (see {@link ExposureLogger})
 */
@ConfigurationProperties(prefix = "experiments")
public record ExperimentProperties(Duration refreshAfter, Exposure exposure) {

    public ExperimentProperties {
        refreshAfter = refreshAfter == null ? Duration.ofSeconds(30) : refreshAfter;
        if (refreshAfter.isZero() || refreshAfter.isNegative()) {
            throw new IllegalArgumentException("experiments.refresh-after must be positive");
        }
        exposure = exposure == null ? new Exposure(0, 0, null, 0, null, null) : exposure;
    }

    /**
     * @param queueCapacity    exposures waiting to be written; when full, new ones are dropped and counted
     * @param batchSize        rows per INSERT batch
     * @param flushInterval    how often the background writer drains the queue
     * @param dedupeMaxEntries (experiment, user) pairs remembered in the JVM to skip repeat writes
     * @param dedupeTtl        how long a pair is remembered
     * @param shutdownTimeout  how long the final flush may take on shutdown
     */
    public record Exposure(int queueCapacity, int batchSize, Duration flushInterval, int dedupeMaxEntries,
                           Duration dedupeTtl, Duration shutdownTimeout) {
        public Exposure {
            queueCapacity = queueCapacity == 0 ? 10_000 : queueCapacity;
            batchSize = batchSize == 0 ? 500 : batchSize;
            flushInterval = flushInterval == null ? Duration.ofMillis(200) : flushInterval;
            dedupeMaxEntries = dedupeMaxEntries == 0 ? 100_000 : dedupeMaxEntries;
            dedupeTtl = dedupeTtl == null ? Duration.ofHours(1) : dedupeTtl;
            shutdownTimeout = shutdownTimeout == null ? Duration.ofSeconds(5) : shutdownTimeout;
            if (queueCapacity < 1 || batchSize < 1 || dedupeMaxEntries < 1 || !positive(flushInterval)
                    || !positive(dedupeTtl) || !positive(shutdownTimeout)) {
                throw new IllegalArgumentException("experiments.exposure.* must all be positive");
            }
        }

        private static boolean positive(Duration d) {
            return !d.isZero() && !d.isNegative();
        }
    }
}
