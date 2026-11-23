package com.platform1.discount.cache;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * TTL jitter. If a million keys are written together (a cache warm-up, a deploy, a Redis flush) with
 * the same TTL they all expire in the same second and the database takes the whole load at once: a
 * "thundering herd". Spreading expiry by +/- a fraction turns that spike into a smooth trickle.
 */
public final class Ttl {

    private Ttl() {}

    public static Duration jittered(Duration base, double fraction, RandomGenerator random) {
        double factor = 1.0 + (random.nextDouble() * 2.0 - 1.0) * fraction; // uniform in [1-f, 1+f)
        return Duration.ofMillis(Math.max(1, Math.round(base.toMillis() * factor)));
    }
}
