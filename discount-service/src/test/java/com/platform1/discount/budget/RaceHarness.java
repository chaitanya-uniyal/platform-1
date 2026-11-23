package com.platform1.discount.budget;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/**
 * Fires {@code attempts} concurrent reserve calls through a fixed pool, released together by a latch so
 * they genuinely overlap. Returns how many were accepted and rejected, and the wall time.
 */
final class RaceHarness {

    record Outcome(int accepted, int rejected, int errors, long elapsedNanos) {}

    static Outcome race(BudgetLedger ledger, String campaignId, IntFunction<String> userForAttempt,
                        BigDecimal amount, int attempts, int threads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger(), rejected = new AtomicInteger(), errors = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            int n = i;
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    ledger.reserve(campaignId, userForAttempt.apply(n), amount);
                    accepted.incrementAndGet();
                } catch (BudgetRejectedException e) {
                    rejected.incrementAndGet();
                } catch (RuntimeException e) {
                    errors.incrementAndGet();
                }
                return null;
            }));
        }
        long t0 = System.nanoTime();
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        long elapsed = System.nanoTime() - t0;
        pool.shutdown();
        return new Outcome(accepted.get(), rejected.get(), errors.get(), elapsed);
    }

    private RaceHarness() {}
}
