package com.platform1.discount.migration.parity;

import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.parity.ParityComparer.Finding;
import com.platform1.discount.migration.parity.RecheckQueue.Suspect;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The sampling mode: runs continuously, comparing a small random sample of keys every round, so the mismatch rate is a
 * live number in Prometheus instead of the result of an occasional job.
 * <pre>
 *   every interval: draw keys from PostgreSQL (TABLESAMPLE SYSTEM) and from ScyllaDB (a random token) -> compare
 *                   -> differences wait recheck-delay -> read both again -> confirmed mismatch or transient
 * </pre>
 * Drawing from both stores matters: a key missing in ScyllaDB can only be drawn from PostgreSQL, and the reverse.
 * Mismatch rate = {@code rate(parity_sample_mismatches_total) / rate(parity_sample_keys_total)}. A sample cannot prove
 * there is NO mismatch: with k bad rows among N, s keys per second find the first one after about N / (k s) seconds.
 * That is why the full scan exists.
 *
 * <p>A failing round (a store down) is counted ({@code parity_sample_errors_total}) and the loop goes on: the checker
 * must keep running through the outages it is there to observe. Suspects whose recheck fails are counted as
 * unchecked.
 */
public final class ParitySampler {

    public record Report(long rounds, long failedRounds, long keysOld, long keysNew, String mismatches, long mismatchesTotal,
                         long transients, long unchecked, String suspects, Duration elapsed) {
        public String line() {
            return "RESULT parity-sample rounds=" + rounds + " failedRounds=" + failedRounds + " keysOld=" + keysOld
                    + " keysNew=" + keysNew + " mismatches=" + mismatchesTotal + " [" + mismatches + "] transient=" + transients
                    + " unchecked=" + unchecked + " suspects=[" + suspects + "] seconds=" + elapsed.toSeconds();
        }
    }

    /** Re-read the planner's row estimate this often (it changes slowly; reading it is one catalog query). */
    static final long ESTIMATE_EVERY_NANOS = TimeUnit.MINUTES.toNanos(1);
    /** TABLESAMPLE SYSTEM returns whole pages, so a round can get more rows than asked; at most this many times more. */
    static final int MAX_OVERSHOOT = 4;
    private static final Logger log = LoggerFactory.getLogger(ParitySampler.class);

    private final OldStoreReader old;
    private final NewStoreScanner scanner;
    private final ParityComparer comparer;
    private final ParityProperties properties;
    private final ParityTally tally;
    private final RecheckQueue queue;
    private final RandomGenerator random;
    private final LongSupplier nanoClock;
    private final LongConsumer sleeper;
    private final Counter errors;
    private final CountDownLatch finished = new CountDownLatch(1);
    private final long started;
    private volatile boolean stopRequested;
    private volatile long lastMismatchNanos;
    private long estimatedRows = -1;
    private long estimatedAt;
    private long rounds;
    private long failedRounds;

    ParitySampler(OldStoreReader old, NewStoreScanner scanner, ParityComparer comparer, ParityProperties properties,
                  ParityTally tally, MeterRegistry registry, RandomGenerator random, LongSupplier nanoClock,
                  LongConsumer sleeper) {
        this.old = old;
        this.scanner = scanner;
        this.comparer = comparer;
        this.properties = properties;
        this.tally = tally;
        this.queue = new RecheckQueue(properties.recheckLimit(), properties.recheckDelay(), nanoClock);
        this.random = random;
        this.nanoClock = nanoClock;
        this.sleeper = sleeper;
        this.errors = Counter.builder("parity.sample.errors").description("sampling rounds that failed (a store unreachable)")
                .register(registry);
        this.started = nanoClock.getAsLong();
        this.lastMismatchNanos = started;
        Gauge.builder("parity.sample.clean.seconds", this, s -> (s.nanoClock.getAsLong() - s.lastMismatchNanos) / 1e9)
                .description("seconds since the last confirmed mismatch (or since the start)").register(registry);
        Gauge.builder("parity.sample.recheck.pending", queue, RecheckQueue::size)
                .description("suspects waiting for their recheck").register(registry);
    }

    /** Asks the loop to stop after the current round; safe from any thread. */
    public void requestStop() {
        stopRequested = true;
    }

    public boolean awaitFinished(Duration timeout) throws InterruptedException {
        return finished.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** Samples until stopped or {@code parity.sample.duration} has passed, then rechecks the suspects still waiting. */
    public Report run() {
        try {
            ParityProperties.Sample sample = properties.sample();
            long interval = sample.interval().toNanos();
            long end = sample.duration().isZero() ? Long.MAX_VALUE : started + sample.duration().toNanos();
            int keysNew = (int) Math.round(sample.keysPerRound() * sample.newShare());
            int keysOld = sample.keysPerRound() - keysNew;
            log.info("parity-sample: {} keys per {} ({} from PostgreSQL, {} from ScyllaDB), recheck after {}",
                    sample.keysPerRound(), sample.interval(), keysOld, keysNew, properties.recheckDelay());
            for (long next = started; !stopRequested && next - end < 0; next += interval) {
                long wait = next - nanoClock.getAsLong();
                if (wait > 0) {
                    sleeper.accept(wait);
                }
                round(keysOld, keysNew);
            }
            for (long wait = queue.nanosUntilNextDue(); wait >= 0; wait = queue.nanosUntilNextDue()) {   // the stragglers
                if (wait > 0) {
                    sleeper.accept(wait);
                }
                recheckDue();
            }
            Report report = new Report(rounds, failedRounds, tally.keysOld(), tally.keysNew(), tally.mismatchesByClass(),
                    tally.mismatchesTotal(), tally.transients(), tally.unchecked(), tally.suspectsByClass(),
                    Duration.ofNanos(nanoClock.getAsLong() - started));
            log.info(report.line());
            return report;
        } finally {
            finished.countDown();
        }
    }

    private void round(int keysOld, int keysNew) {
        rounds++;
        try {
            if (keysOld > 0) {
                List<EntitlementRow> rows = sampleOld(keysOld);
                tally.keys(true, rows.size());
                comparer.fromOld(rows).forEach(this::firstLook);
            }
            if (keysNew > 0) {
                List<EntitlementRow> rows = scanner.sample(random.nextLong(), keysNew);
                tally.keys(false, rows.size());
                comparer.fromNew(rows).forEach(this::firstLook);
            }
        } catch (RuntimeException e) {
            failedRound(e);
        }
        recheckDue();
    }

    private List<EntitlementRow> sampleOld(int wanted) {
        long now = nanoClock.getAsLong();
        if (estimatedRows < 0 || now - estimatedAt >= ESTIMATE_EVERY_NANOS) {
            estimatedRows = old.estimatedRows();
            estimatedAt = now;
        }
        if (estimatedRows <= 0) {
            return List.of();
        }
        List<EntitlementRow> rows = old.sample(Math.min(100.0, 100.0 * wanted / estimatedRows));
        int max = wanted * MAX_OVERSHOOT;
        if (rows.size() <= max) {
            return rows;
        }
        List<EntitlementRow> shuffled = new ArrayList<>(rows);
        Collections.shuffle(shuffled, random);
        return shuffled.subList(0, max);
    }

    private void firstLook(Finding f) {
        if (f.difference().isMismatch()) {
            tally.suspect(f.difference());
            if (!queue.offer(f.userId(), f.difference())) {
                tally.uncheckedSuspect();
            }
        }
    }

    private void recheckDue() {
        for (List<Suspect> due = queue.takeDue(properties.pageSize()); !due.isEmpty(); due = queue.takeDue(properties.pageSize())) {
            long before = tally.mismatchesTotal();
            try {
                tally.recheck(comparer, due);
            } catch (RuntimeException e) {
                due.forEach(k -> tally.uncheckedSuspect());
                failedRound(e);
            }
            if (tally.mismatchesTotal() > before) {
                lastMismatchNanos = nanoClock.getAsLong();
            }
        }
    }

    private void failedRound(RuntimeException e) {
        failedRounds++;
        errors.increment();
        if (failedRounds <= 10 || failedRounds % 60 == 0) {        // an outage must not flood the log
            log.warn("parity-sample: round failed ({} so far): {}", failedRounds, e.getMessage());
        }
    }
}
