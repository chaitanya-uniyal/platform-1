package com.platform1.discount.rollout;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The parts every shadow needs, so that each shadow obeys the same rules: it never slows the served request (its own
 * small pool), it never piles up (a bounded queue that rejects when full, and a bounded number of pending rechecks),
 * and it never floods the log. Used by {@link ShadowComparator} (legacy vs precomputed) and by the read cutover's
 * store shadow (PostgreSQL vs ScyllaDB).
 */
public final class ShadowPool {

    private ShadowPool() {
    }

    /** Daemon threads; a full queue throws {@link java.util.concurrent.RejectedExecutionException} (count it as skipped). */
    public static ThreadPoolExecutor bounded(String threadName, int threads, int queue) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queue), r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    /** Runs each task {@code delay} later on one daemon thread; beyond {@code max} pending tasks, new ones are dropped. */
    @SuppressWarnings("resource")   // one daemon thread for the life of the JVM; pending rechecks die with it
    public static Consumer<Runnable> delayed(String threadName, Duration delay, int max) {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        long millis = delay.toMillis();
        return task -> {
            if (scheduler.getQueue().size() < max) {
                scheduler.schedule(task, millis, TimeUnit.MILLISECONDS);
            }
        };
    }

    /** At most {@code perSecond} log lines per wall-clock second. */
    public static final class LogLimiter {

        private final int perSecond;
        private final AtomicLong window = new AtomicLong();
        private final AtomicInteger inWindow = new AtomicInteger();

        public LogLimiter(int perSecond) {
            this.perSecond = perSecond;
        }

        public boolean tryAcquire() {
            long second = System.currentTimeMillis() / 1000;
            long w = window.get();
            if (w != second && window.compareAndSet(w, second)) {
                inWindow.set(0);
            }
            return inWindow.incrementAndGet() <= perSecond;
        }
    }
}
