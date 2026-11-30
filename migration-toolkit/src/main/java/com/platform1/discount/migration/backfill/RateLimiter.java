package com.platform1.discount.migration.backfill;

import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.concurrent.locks.LockSupport;

/**
 * Token bucket: at most {@code permitsPerSecond} on average, with bursts of at most one second's worth. A caller that
 * takes more than is available goes into debt and sleeps until the debt is repaid, so the long-run rate is exact.
 * Clock and sleep are injectable so the tests need no real waiting.
 */
public final class RateLimiter {

    private final double permitsPerNano;
    private final double capacity;
    private final LongSupplier clock;
    private final LongConsumer sleeper;
    private double tokens;
    private long last;

    public RateLimiter(double permitsPerSecond) {
        this(permitsPerSecond, System::nanoTime, LockSupport::parkNanos);
    }

    RateLimiter(double permitsPerSecond, LongSupplier clock, LongConsumer sleeper) {
        if (!(permitsPerSecond > 0) || Double.isInfinite(permitsPerSecond)) {
            throw new IllegalArgumentException("permitsPerSecond must be > 0 and finite, was " + permitsPerSecond);
        }
        this.permitsPerNano = permitsPerSecond / 1e9;
        this.capacity = permitsPerSecond;
        this.clock = clock;
        this.sleeper = sleeper;
        this.last = clock.getAsLong();
    }

    /** Takes {@code permits}, sleeping if needed; returns the nanoseconds slept. */
    public synchronized long acquire(int permits) {
        if (permits < 1) {
            throw new IllegalArgumentException("permits must be >= 1, was " + permits);
        }
        long now = clock.getAsLong();
        tokens = Math.min(capacity, tokens + (now - last) * permitsPerNano);
        last = now;
        tokens -= permits;
        if (tokens >= 0) {
            return 0;
        }
        long wait = (long) Math.ceil(-tokens / permitsPerNano);
        sleeper.accept(wait);
        return wait;
    }
}
