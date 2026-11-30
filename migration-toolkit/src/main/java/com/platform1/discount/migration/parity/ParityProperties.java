package com.platform1.discount.migration.parity;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code parity.*} (defaults in application.yml).
 *
 * @param pageSize            rows per page in the full scan, keys per batch in every lookup
 * @param rowsPerSecond       full scan: read rate limit per store, to protect both live stores
 * @param recheckDelay        how long a suspect waits before both stores are read again. Longer than a dual write
 *                            normally takes to reach both stores (milliseconds), so a write in flight is not counted
 *                            as a mismatch; a divergence that outlives it is real, whatever its cause
 * @param recheckLimit        suspects kept for the recheck at most; beyond that they are counted as UNCHECKED (and fail
 *                            the scan): memory stays bounded when the stores are far apart
 * @param queryTimeoutSeconds per PostgreSQL statement
 * @param sample              the continuous sampling mode
 */
@ConfigurationProperties("parity")
public record ParityProperties(int pageSize, double rowsPerSecond, Duration recheckDelay, int recheckLimit,
                               int queryTimeoutSeconds, Sample sample) {

    /**
     * @param keysPerSecond about this many keys compared per second, both sides together
     * @param interval      one sampling round per interval
     * @param newShare      share of the keys drawn from ScyllaDB (the rest from PostgreSQL). Each side can only find
     *                      what the other lacks: missing in new is found from PostgreSQL, missing in old from ScyllaDB
     * @param duration      stop after this long (drills, tests); 0 = run until stopped (SIGTERM)
     */
    public record Sample(double keysPerSecond, Duration interval, double newShare, Duration duration) {
        public Sample {
            if (!(keysPerSecond > 0) || Double.isInfinite(keysPerSecond) || interval == null || interval.isNegative()
                    || interval.isZero() || !(newShare >= 0 && newShare <= 1) || duration == null || duration.isNegative()) {
                throw new IllegalArgumentException("invalid parity.sample: keys-per-second=" + keysPerSecond
                        + " interval=" + interval + " new-share=" + newShare + " duration=" + duration);
            }
        }

        /** Keys per round, at least 1. */
        public int keysPerRound() {
            return (int) Math.max(1, Math.round(keysPerSecond * interval.toNanos() / 1e9));
        }
    }

    public ParityProperties {
        if (pageSize < 1 || !(rowsPerSecond > 0) || recheckDelay == null || recheckDelay.isNegative() || recheckLimit < 0
                || queryTimeoutSeconds < 1 || sample == null) {
            throw new IllegalArgumentException("invalid parity settings: page-size=" + pageSize + " rows-per-second="
                    + rowsPerSecond + " recheck-delay=" + recheckDelay + " recheck-limit=" + recheckLimit
                    + " query-timeout-seconds=" + queryTimeoutSeconds + " sample=" + sample);
        }
    }
}
