package com.platform1.discount.refresh.throttle;

import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * Token bucket, safe for many threads: tokens accrue at {@code rate} per second up to one second's worth (the largest
 * burst), and a caller takes as many as the rows it is about to write. A caller that takes more than there is goes into
 * debt and waits until the debt is repaid, so the long-run rate is exact even when one batch is larger than the bucket.
 *
 * <p>Unlike the toolkit's backfill limiter (one thread), the wait happens OUTSIDE the lock: a caller reserves its
 * tokens (the debt grows) under the lock, then sleeps on its own. Eight workers therefore wait in parallel, each for
 * its place in the queue, instead of one sleeping while the other seven block on the monitor.
 *
 * <p>The rate can change while callers wait ({@link #setRate}): tokens earned so far are credited at the old rate, the
 * debt carries over and is repaid at the new one. The bucket starts empty (no burst at start-up).
 */
public final class TokenBucket {

    private static final double NANOS_PER_SECOND = 1e9;

    private final LongSupplier clock;
    private final LongConsumer sleeper;
    private double perNano;
    private double capacity;
    private double tokens;
    private long last;

    public TokenBucket(double perSecond) {
        this(perSecond, System::nanoTime, TokenBucket::sleep);
    }

    /** Clock and sleep injectable: the unit tests need no real waiting. */
    TokenBucket(double perSecond, LongSupplier clock, LongConsumer sleeper) {
        this.clock = clock;
        this.sleeper = sleeper;
        this.last = clock.getAsLong();
        apply(perSecond);
    }

    /** Takes {@code permits}, waiting if needed; returns the nanoseconds waited. */
    public long acquire(int permits) {
        long wait = reserve(permits);
        if (wait > 0) {
            sleeper.accept(wait);
        }
        return wait;
    }

    /** Takes the permits now (possibly into debt) and returns how long this caller must wait for them. */
    synchronized long reserve(int permits) {
        if (permits < 1) {
            throw new IllegalArgumentException("permits must be >= 1, was " + permits);
        }
        refill();
        tokens -= permits;
        return tokens >= 0 ? 0 : (long) Math.ceil(-tokens / perNano);
    }

    public synchronized void setRate(double perSecond) {
        refill();
        apply(perSecond);
        tokens = Math.min(tokens, capacity);
    }

    public synchronized double rate() {
        return perNano * NANOS_PER_SECOND;
    }

    private void apply(double perSecond) {
        if (!(perSecond > 0) || Double.isInfinite(perSecond)) {
            throw new IllegalArgumentException("the rate must be > 0 and finite, was " + perSecond);
        }
        perNano = perSecond / NANOS_PER_SECOND;
        capacity = perSecond;   // one second's worth
    }

    private void refill() {
        long now = clock.getAsLong();
        tokens = Math.min(capacity, tokens + (now - last) * perNano);
        last = now;
    }

    /**
     * Sleeps the whole time even across spurious wake-ups. An interrupt (shutdown) ends the wait early and stays set:
     * the batch then goes ahead, as a batch already inside JDBC would.
     */
    static void sleep(long nanos) {
        long deadline = System.nanoTime() + nanos;
        for (long left = nanos; left > 0 && !Thread.currentThread().isInterrupted(); left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }
}
