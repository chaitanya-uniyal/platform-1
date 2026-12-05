package com.platform1.discount.refresh.throttle;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code throttle.*}: how fast a worker process may write entitlements (defaults and their measured reasons in
 * application.yml). All rates are PER PROCESS: its workers share one bucket.
 *
 * @param maxRowsPerSecond      the cap (the token bucket's rate when the store is healthy); never exceeded
 * @param minRowsPerSecond      the floor the adaptive part never goes below (the cycle must still finish)
 * @param adaptive              false: a fixed rate of {@code maxRowsPerSecond}
 * @param targetMicrosPerRow    the store's write latency (upserts + commit, per row written, averaged over a window)
 *                              above which the rate is cut
 * @param decreaseFactor        the rate is multiplied by this when a window is above the target (0 < f < 1)
 * @param increaseRowsPerSecond added to the rate after a window at or below the target, up to the cap
 * @param adjustEvery           the length of a window: one decision per window
 * @param minSampleRows         a window with fewer rows written decides nothing (too little evidence)
 * @param cutAfterWindows       consecutive windows above the target before a cut: a SUSTAINED rise, not one slow
 *                              second (counting starts again after each cut)
 */
@ConfigurationProperties("throttle")
public record ThrottleProperties(int maxRowsPerSecond, int minRowsPerSecond, boolean adaptive, double targetMicrosPerRow,
                                 double decreaseFactor, int increaseRowsPerSecond, Duration adjustEvery,
                                 int minSampleRows, int cutAfterWindows) {

    public ThrottleProperties {
        if (minRowsPerSecond < 1 || maxRowsPerSecond < minRowsPerSecond) {
            throw new IllegalArgumentException("throttle: need 1 <= min-rows-per-second <= max-rows-per-second, got "
                    + minRowsPerSecond + " and " + maxRowsPerSecond);
        }
        if (!(targetMicrosPerRow > 0) || Double.isInfinite(targetMicrosPerRow)) {
            throw new IllegalArgumentException("throttle.target-micros-per-row must be > 0, was " + targetMicrosPerRow);
        }
        if (!(decreaseFactor > 0 && decreaseFactor < 1)) {
            throw new IllegalArgumentException("throttle.decrease-factor must be between 0 and 1, was " + decreaseFactor);
        }
        if (increaseRowsPerSecond < 1 || minSampleRows < 1 || cutAfterWindows < 1) {
            throw new IllegalArgumentException("throttle.increase-rows-per-second, throttle.min-sample-rows and "
                    + "throttle.cut-after-windows must be >= 1");
        }
        if (adjustEvery == null || adjustEvery.isZero() || adjustEvery.isNegative()) {
            throw new IllegalArgumentException("throttle.adjust-every must be > 0, was " + adjustEvery);
        }
    }

    /** The lowest rate this configuration can reach: the floor if adaptive, else the fixed cap. */
    public int lowestRowsPerSecond() {
        return adaptive ? minRowsPerSecond : maxRowsPerSecond;
    }
}
