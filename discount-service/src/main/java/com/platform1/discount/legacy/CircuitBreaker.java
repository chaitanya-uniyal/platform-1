package com.platform1.discount.legacy;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * A count-based circuit breaker for the order service (Phase 7 open issue: with only timeouts and a bulkhead, a dead
 * order service still cost every legacy request up to the 500 ms read timeout).
 * <pre>
 *   CLOSED  --(failureThreshold consecutive failures)-->  OPEN    (every call fails at once, no network)
 *   OPEN    --(openFor elapsed)-->                         HALF_OPEN (exactly ONE trial call goes through)
 *   HALF_OPEN --trial succeeds--> CLOSED;  --trial fails--> OPEN again (for another openFor)
 * </pre>
 * Consecutive failures, not a failure rate: the legacy path is a migration fallback with modest traffic, and "5 in a
 * row" is easy to reason about. A success resets the count. Hand-written (about 50 lines) rather than Resilience4j:
 * the Spring Boot BOM does not manage it, and the platform's plan does not name it. Thread-safe (synchronized; the
 * call itself runs outside the lock).
 */
public final class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final int failureThreshold;
    private final long openForNanos;
    private final LongSupplier nanoClock;
    private State state = State.CLOSED;
    private int consecutiveFailures;
    private long openedAt;
    private boolean trialInFlight;

    public CircuitBreaker(int failureThreshold, Duration openFor, LongSupplier nanoClock) {
        if (failureThreshold < 1 || openFor.isNegative() || openFor.isZero()) {
            throw new IllegalArgumentException("circuit breaker: failure-threshold >= 1 and open-for > 0 required");
        }
        this.failureThreshold = failureThreshold;
        this.openForNanos = openFor.toNanos();
        this.nanoClock = nanoClock;
    }

    public static CircuitBreaker defaults() {
        return new CircuitBreaker(5, Duration.ofSeconds(5), System::nanoTime);
    }

    /** May a call go out now? False means fail fast. A true in HALF_OPEN is the one trial call. */
    public synchronized boolean tryAcquire() {
        if (state == State.OPEN && nanoClock.getAsLong() - openedAt >= openForNanos) {
            state = State.HALF_OPEN;
            trialInFlight = false;
        }
        return switch (state) {
            case CLOSED -> true;
            case OPEN -> false;
            case HALF_OPEN -> {
                if (trialInFlight) {
                    yield false;
                }
                trialInFlight = true;
                yield true;
            }
        };
    }

    /** The acquired call never went out (for example, the bulkhead was full): no verdict, free the trial slot. */
    public synchronized void onAbandoned() {
        trialInFlight = false;
    }

    public synchronized void onSuccess() {
        consecutiveFailures = 0;
        state = State.CLOSED;
        trialInFlight = false;
    }

    public synchronized void onFailure() {
        consecutiveFailures++;
        if (state == State.HALF_OPEN || consecutiveFailures >= failureThreshold) {
            state = State.OPEN;
            openedAt = nanoClock.getAsLong();
            trialInFlight = false;
        }
    }

    public synchronized State state() {
        return state;
    }
}
