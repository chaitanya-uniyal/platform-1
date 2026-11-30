package com.platform1.discount.migration.bench;

import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.SplittableRandom;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

/**
 * Open-model load: requests are STARTED on a fixed schedule ({@code rate} per second) whether or not earlier ones
 * finished, as real traffic does. A single dispatcher thread hands each request, with its scheduled time, to a pool of
 * workers; latency is measured from the SCHEDULED time, so waiting for a free worker counts (no coordinated omission:
 * a slow store cannot hide by lowering the request rate). If the backlog exceeds 2 s of work the run stops early and
 * is marked saturated.
 */
public final class OpenLoopRunner {

    /** @param readShare share of operations that are reads (the rest are "upsert if newer") */
    public record Settings(int rate, Duration warmup, Duration duration, double readShare, int workers, long seed) {
        public Settings {
            if (rate < 1 || workers < 1 || !(readShare >= 0 && readShare <= 1) || warmup.isNegative() || duration.isZero()
                    || duration.isNegative()) {
                throw new IllegalArgumentException("invalid bench settings: rate=" + rate + " workers=" + workers
                        + " readShare=" + readShare + " warmup=" + warmup + " duration=" + duration);
            }
        }
    }

    /** Microseconds. */
    public record Percentiles(long count, long p50, long p99, long p999, long max) {
        static Percentiles of(Histogram h) {
            return new Percentiles(h.getTotalCount(), h.getValueAtPercentile(50), h.getValueAtPercentile(99),
                    h.getValueAtPercentile(99.9), h.getMaxValue());
        }
    }

    public record Result(String store, int targetRate, double achievedRate, Percentiles reads, Percentiles writes,
                         long errors, String firstError, long maxBacklog, boolean saturated, double clientCpu) {

        public String line() {
            return String.format(java.util.Locale.ROOT,
                    "RESULT store=%s target=%d/s achieved=%.0f/s saturated=%s errors=%d maxBacklog=%d clientCpu=%.0f%% "
                            + "read[n=%d p50=%dus p99=%dus p99.9=%dus max=%dus] write[n=%d p50=%dus p99=%dus p99.9=%dus max=%dus]%s",
                    store, targetRate, achievedRate, saturated, errors, maxBacklog, clientCpu * 100,
                    reads.count(), reads.p50(), reads.p99(), reads.p999(), reads.max(),
                    writes.count(), writes.p50(), writes.p99(), writes.p999(), writes.max(),
                    firstError == null ? "" : " firstError=\"" + firstError + "\"");
        }
    }

    public Result run(StoreClient client, SyntheticPopulation population, ZipfKeys keys, Settings s) {
        Recorder reads = new Recorder(3);
        Recorder writes = new Recorder(3);
        AtomicLong errors = new AtomicLong();
        AtomicLong measuredDone = new AtomicLong();
        String[] firstError = new String[1];
        // Versions newer than anything already stored, and newer than any earlier run: (seconds since 2023-11-14) * 1e6.
        long versionBase = (System.currentTimeMillis() / 1000 - 1_700_000_000L) * 1_000_000L;
        AtomicLong sequence = new AtomicLong();
        SplittableRandom random = new SplittableRandom(s.seed());

        ThreadPoolExecutor pool = new ThreadPoolExecutor(s.workers(), s.workers(), 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        pool.prestartAllCoreThreads();
        long interval = 1_000_000_000L / s.rate();
        long start = System.nanoTime() + 50_000_000L;
        long measureFrom = start + s.warmup().toNanos();
        long end = measureFrom + s.duration().toNanos();
        long backlogLimit = 2L * s.rate();
        long maxBacklog = 0;
        boolean stoppedEarly = false;
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        long cpuAtMeasure = -1;

        for (long i = 0; ; i++) {
            long due = start + i * interval;
            if (due >= end) {
                break;
            }
            long wait;
            while ((wait = due - System.nanoTime()) > 0) {
                LockSupport.parkNanos(wait);
            }
            if (cpuAtMeasure < 0 && due >= measureFrom) {
                cpuAtMeasure = os.getProcessCpuTime();
                reads.reset();
                writes.reset();
            }
            long backlog = pool.getQueue().size();
            if (due >= measureFrom) {
                maxBacklog = Math.max(maxBacklog, backlog);   // the warm-up may queue (connections opening, JIT)
            }
            if (backlog > backlogLimit) {
                stoppedEarly = true;
                break;
            }
            int rank = keys.rank(random.nextDouble());
            boolean isRead = random.nextDouble() < s.readShare();
            pool.execute(() -> {
                try {
                    SyntheticUser u = population.user(rank);
                    if (isRead) {
                        client.read(u.userId());
                    } else {
                        long v = u.version() + versionBase + sequence.incrementAndGet();
                        client.write(new EntitlementRow(u.userId(), u.firstOrderEligible(), u.repeatTier(), v, u.updatedAt()));
                    }
                    long micros = (System.nanoTime() - due) / 1_000;
                    if (due >= measureFrom) {
                        (isRead ? reads : writes).recordValue(Math.max(1, micros));
                        measuredDone.incrementAndGet();
                    }
                } catch (RuntimeException e) {
                    if (errors.getAndIncrement() == 0) {
                        firstError[0] = e.getClass().getSimpleName() + ": " + e.getMessage();
                    }
                }
            });
        }
        long dispatchEnd = System.nanoTime();
        pool.shutdown();
        try {
            if (!pool.awaitTermination(60, TimeUnit.SECONDS)) {
                pool.shutdownNow();
                stoppedEarly = true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
        long measuredNanos = Math.max(1, Math.min(dispatchEnd, end) - measureFrom);
        double cpu = cpuAtMeasure < 0 ? 0 : (double) (os.getProcessCpuTime() - cpuAtMeasure)
                / ((System.nanoTime() - measureFrom) * (double) Runtime.getRuntime().availableProcessors());
        boolean saturated = stoppedEarly || maxBacklog > s.rate() / 10;   // more than 100 ms of work waiting for a worker
        return new Result(client.name(), s.rate(), measuredDone.get() * 1e9 / measuredNanos,
                Percentiles.of(reads.getIntervalHistogram()), Percentiles.of(writes.getIntervalHistogram()),
                errors.get(), firstError[0], maxBacklog, saturated, cpu);
    }
}
