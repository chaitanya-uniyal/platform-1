package com.platform1.discount.migration.parity;

import com.platform1.discount.migration.backfill.RateLimiter;
import com.platform1.discount.migration.backfill.SourcePager;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import com.platform1.discount.migration.parity.ParityComparer.Finding;
import com.platform1.discount.migration.parity.RecheckQueue.Suspect;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The full scan: compares EVERY key, in both directions, and passes only if no difference survives the recheck. It is
 * the gate before each read-cutover step (Phase 6): {@code parity-scan} exits 0 on PASS, 1 on FAIL.
 * <ol>
 *   <li><b>PostgreSQL to ScyllaDB.</b> Every PostgreSQL row in key order (keyset pages), looked up in ScyllaDB. Finds
 *       missing in new, stale in new, newer in new and same version, different content.</li>
 *   <li><b>ScyllaDB to PostgreSQL.</b> Every ScyllaDB row in token order, looked up in PostgreSQL. Finds only what
 *       the first pass cannot see: rows that exist in ScyllaDB alone (missing in old). Rows in both stores were
 *       compared in the first pass.</li>
 *   <li><b>Recheck.</b> Each suspect is read again from both stores {@code recheck-delay} after it was found. Still
 *       different: a confirmed mismatch, counted under its class at that moment. Equal: transient (a write was in
 *       flight between the two reads of the first look).</li>
 * </ol>
 * Not a snapshot: the stores keep changing while it runs. A row created after the first pass went past its key is
 * compared by neither pass unless it exists only in ScyllaDB. The sampler, the next scan, and the reconcile sweep
 * cover it. Both passes are rate limited ({@code parity.rows-per-second}) to protect the live stores.
 */
public final class ParityScan {

    public record Report(long keysOld, long keysNew, String suspects, String mismatches, long mismatchesTotal,
                         long transients, long unchecked, Duration elapsed) {
        public boolean passed() {
            return mismatchesTotal == 0 && unchecked == 0;
        }

        public String line() {
            return "RESULT parity-scan verdict=" + (passed() ? "PASS" : "FAIL") + " keysOld=" + keysOld + " keysNew=" + keysNew
                    + " mismatches=" + mismatchesTotal + " [" + mismatches + "] transient=" + transients
                    + " unchecked=" + unchecked + " suspects=[" + suspects + "] seconds=" + elapsed.toSeconds();
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ParityScan.class);

    private final SourcePager pager;
    private final NewStoreScanner scanner;
    private final ParityComparer comparer;
    private final RateLimiter limiter;
    private final int pageSize;
    private final RecheckQueue queue;
    private final ParityTally tally;
    private final LongSupplier nanoClock;
    private final LongConsumer sleeper;

    ParityScan(SourcePager pager, NewStoreScanner scanner, ParityComparer comparer, RateLimiter limiter,
               ParityProperties properties, ParityTally tally, LongSupplier nanoClock, LongConsumer sleeper) {
        this.pager = pager;
        this.scanner = scanner;
        this.comparer = comparer;
        this.limiter = limiter;
        this.pageSize = properties.pageSize();
        this.queue = new RecheckQueue(properties.recheckLimit(), properties.recheckDelay(), nanoClock);
        this.tally = tally;
        this.nanoClock = nanoClock;
        this.sleeper = sleeper;
    }

    public Report run() {
        long started = nanoClock.getAsLong();
        for (List<EntitlementRow> page = pager.page(SourcePager.START, pageSize); !page.isEmpty();
             page = pager.page(page.get(page.size() - 1).userId(), pageSize)) {
            limiter.acquire(page.size());
            tally.keys(true, page.size());
            comparer.fromOld(page).forEach(f -> firstLook(f, true));
        }
        log.info("parity-scan: PostgreSQL to ScyllaDB done, {} keys; ScyllaDB to PostgreSQL next", tally.keysOld());
        List<String> invalid = new ArrayList<>();
        scanner.scan(pageSize, page -> {
            limiter.acquire(page.size());
            tally.keys(false, page.size());
            comparer.fromNew(page).stream()
                    .filter(f -> f.difference() == Difference.MISSING_IN_OLD)    // the rest was the first pass's job
                    .forEach(f -> firstLook(f, false));
        }, invalid::add);
        tally.keys(false, invalid.size());
        comparer.invalidInNew(invalid).stream()
                .filter(f -> f.old().isEmpty())                                  // with a PostgreSQL row: found by the first pass
                .forEach(f -> firstLook(f, false));
        log.info("parity-scan: ScyllaDB to PostgreSQL done, {} keys; rechecking {} suspects", tally.keysNew(), queue.size());
        for (long wait = queue.nanosUntilNextDue(); wait >= 0; wait = queue.nanosUntilNextDue()) {
            if (wait > 0) {
                sleeper.accept(wait);
            }
            List<Suspect> due = queue.takeDue(pageSize);
            if (!due.isEmpty()) {
                tally.recheck(comparer, due);
            }
        }
        Report report = new Report(tally.keysOld(), tally.keysNew(), tally.suspectsByClass(), tally.mismatchesByClass(),
                tally.mismatchesTotal(), tally.transients(), tally.unchecked(),
                Duration.ofNanos(nanoClock.getAsLong() - started));
        log.info(report.line());
        return report;
    }

    private void firstLook(Finding f, boolean fromOld) {
        if (f.difference().isMismatch()) {
            tally.suspect(f.difference(), fromOld);
            if (!queue.offer(f.userId(), f.difference(), fromOld)) {
                tally.uncheckedSuspect();
            }
        }
    }
}
