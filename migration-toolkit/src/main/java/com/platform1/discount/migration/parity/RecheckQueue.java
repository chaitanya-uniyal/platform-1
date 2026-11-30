package com.platform1.discount.migration.parity;

import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Suspects waiting for their second look. A comparison during dual writes can catch a write between its two reads; a
 * real divergence is still there {@code delay} later, a write in flight is not. The delay is the same for every
 * suspect, so the queue is first in, first due. Bounded: when full, {@link #offer} refuses and the caller counts the
 * suspect as unchecked. Not thread-safe (each user runs one loop).
 */
final class RecheckQueue {

    /** @param fromOld the key was drawn from PostgreSQL (false: from ScyllaDB) */
    record Suspect(String userId, Difference first, boolean fromOld, long dueNanos) {
    }

    private final ArrayDeque<Suspect> queue = new ArrayDeque<>();
    private final int limit;
    private final long delayNanos;
    private final LongSupplier nanoClock;

    RecheckQueue(int limit, Duration delay, LongSupplier nanoClock) {
        this.limit = limit;
        this.delayNanos = delay.toNanos();
        this.nanoClock = nanoClock;
    }

    /** @return false if the queue is full (the suspect is not kept) */
    boolean offer(String userId, Difference first, boolean fromOld) {
        if (queue.size() >= limit) {
            return false;
        }
        queue.addLast(new Suspect(userId, first, fromOld, nanoClock.getAsLong() + delayNanos));
        return true;
    }

    /** Removes and returns up to {@code max} suspects that are due now, oldest first. */
    List<Suspect> takeDue(int max) {
        long now = nanoClock.getAsLong();
        List<Suspect> due = new ArrayList<>();
        while (due.size() < max && !queue.isEmpty() && queue.peekFirst().dueNanos() - now <= 0) {
            due.add(queue.pollFirst());
        }
        return due;
    }

    /** Nanoseconds until the oldest suspect is due (0 if due now); -1 if the queue is empty. */
    long nanosUntilNextDue() {
        if (queue.isEmpty()) {
            return -1;
        }
        return Math.max(0, queue.peekFirst().dueNanos() - nanoClock.getAsLong());
    }

    int size() {
        return queue.size();
    }
}
