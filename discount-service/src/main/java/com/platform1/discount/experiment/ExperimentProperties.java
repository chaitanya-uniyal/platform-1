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
        exposure = exposure == null ? Exposure.defaults() : exposure;
    }

    /**
     * A missing setting takes its default; an explicit value must be valid (an explicit 0 fails at startup rather than
     * silently meaning "default").
     *
     * @param queueCapacity    exposures waiting to be written; when full, new ones are dropped and counted
     * @param batchSize        rows per INSERT batch
     * @param flushInterval    how often the background writer drains the queue (also the retry interval)
     * @param dedupeMaxEntries (experiment, user) pairs remembered in the JVM to skip repeat writes
     * @param dedupeTtl        how long a pair is remembered
     * @param writeTimeout     statement timeout for one INSERT batch, so a stuck database cannot hold the writer
     * @param maxAttempts      write attempts per exposure before it is given up (counted as failed)
     * @param shutdownTimeout  total time shutdown may spend waiting for the writer and doing the final flush
     */
    public record Exposure(Integer queueCapacity, Integer batchSize, Duration flushInterval, Integer dedupeMaxEntries,
                           Duration dedupeTtl, Duration writeTimeout, Integer maxAttempts, Duration shutdownTimeout) {
        public Exposure {
            queueCapacity = queueCapacity == null ? 10_000 : queueCapacity;
            batchSize = batchSize == null ? 500 : batchSize;
            flushInterval = flushInterval == null ? Duration.ofMillis(200) : flushInterval;
            dedupeMaxEntries = dedupeMaxEntries == null ? 100_000 : dedupeMaxEntries;
            dedupeTtl = dedupeTtl == null ? Duration.ofHours(1) : dedupeTtl;
            writeTimeout = writeTimeout == null ? Duration.ofSeconds(5) : writeTimeout;
            maxAttempts = maxAttempts == null ? 5 : maxAttempts;
            shutdownTimeout = shutdownTimeout == null ? Duration.ofSeconds(5) : shutdownTimeout;
            if (queueCapacity < 1 || batchSize < 1 || dedupeMaxEntries < 1 || maxAttempts < 1
                    || !positive(flushInterval) || !positive(dedupeTtl) || !positive(shutdownTimeout)
                    || writeTimeout.toSeconds() < 1) {
                throw new IllegalArgumentException(
                        "experiments.exposure.*: counts and durations must be positive, write-timeout at least 1s");
            }
        }

        public static Exposure defaults() {
            return new Exposure(null, null, null, null, null, null, null, null);
        }

        private static boolean positive(Duration d) {
            return !d.isZero() && !d.isNegative();
        }
    }
}
