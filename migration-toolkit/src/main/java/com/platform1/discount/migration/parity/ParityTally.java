package com.platform1.discount.migration.parity;

import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import com.platform1.discount.migration.parity.ParityComparer.Finding;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import com.platform1.discount.migration.parity.RecheckQueue.Suspect;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What one parity mode found, counted twice: as Micrometer counters ({@code parity.scan.*} or {@code parity.sample.*},
 * for Prometheus) and as exact totals (for the RESULT line and the exit code). The counters, the same shape in both
 * modes:
 * <ul>
 *   <li>{@code keys{side}}: keys compared at the first look, by the store they were drawn from (old, new);</li>
 *   <li>{@code suspects{class,side}}: first looks that differed;</li>
 *   <li>{@code mismatches{class,side}}: suspects still different at the recheck, by their class then. The mismatch
 *       rate is {@code rate(mismatches) / rate(keys)};</li>
 *   <li>{@code transient{class,side}}: suspects equal at the recheck (a write in flight), by their first class;</li>
 *   <li>{@code unchecked}: suspects dropped because the recheck queue was full.</li>
 * </ul>
 * {@code side} is the store the key was drawn from (old = PostgreSQL, new = ScyllaDB), so a person can see which
 * side's sample found what. Every class is registered up front, so a class that never occurs is exported as 0, not missing: a missing series
 * cannot be told apart from a checker that is not running. The first few confirmed mismatches of each class are
 * logged with both rows, which is what a person needs to start investigating.
 */
final class ParityTally {

    static final int EXAMPLES_PER_CLASS = 10;
    private static final Logger log = LoggerFactory.getLogger(ParityTally.class);

    private final Map<String, Counter> suspectCounters = new HashMap<>();
    private final Map<String, Counter> mismatchCounters = new HashMap<>();
    private final Map<String, Counter> transientCounters = new HashMap<>();
    private final Map<Difference, AtomicLong> suspects = new EnumMap<>(Difference.class);
    private final Map<Difference, AtomicLong> mismatches = new EnumMap<>(Difference.class);
    private final Counter keysOldCounter;
    private final Counter keysNewCounter;
    private final Counter uncheckedCounter;
    private final AtomicLong keysOld = new AtomicLong();
    private final AtomicLong keysNew = new AtomicLong();
    private final AtomicLong transients = new AtomicLong();
    private final AtomicLong unchecked = new AtomicLong();

    ParityTally(MeterRegistry registry, String prefix) {
        for (Difference d : Difference.values()) {
            if (d.isMismatch()) {
                String tag = label(d);
                for (boolean fromOld : new boolean[] {true, false}) {
                    String side = side(fromOld);
                    suspectCounters.put(key(d, fromOld), Counter.builder(prefix + ".suspects").tag("class", tag).tag("side", side)
                            .description("first looks that differed").register(registry));
                    mismatchCounters.put(key(d, fromOld), Counter.builder(prefix + ".mismatches").tag("class", tag)
                            .tag("side", side).description("keys still different at the recheck").register(registry));
                    transientCounters.put(key(d, fromOld), Counter.builder(prefix + ".transient").tag("class", tag)
                            .tag("side", side).description("suspects equal at the recheck (a write in flight)").register(registry));
                }
                suspects.put(d, new AtomicLong());
                mismatches.put(d, new AtomicLong());
            }
        }
        keysOldCounter = Counter.builder(prefix + ".keys").tag("side", "old").description("keys compared").register(registry);
        keysNewCounter = Counter.builder(prefix + ".keys").tag("side", "new").description("keys compared").register(registry);
        uncheckedCounter = Counter.builder(prefix + ".unchecked").description("suspects not rechecked: queue full")
                .register(registry);
    }

    static String label(Difference d) {
        return d.name().toLowerCase(Locale.ROOT);
    }

    static String side(boolean fromOld) {
        return fromOld ? "old" : "new";
    }

    private static String key(Difference d, boolean fromOld) {
        return d.name() + '/' + side(fromOld);
    }

    void keys(boolean fromOld, int n) {
        (fromOld ? keysOldCounter : keysNewCounter).increment(n);
        (fromOld ? keysOld : keysNew).addAndGet(n);
    }

    void suspect(Difference d, boolean fromOld) {
        suspectCounters.get(key(d, fromOld)).increment();
        suspects.get(d).incrementAndGet();
    }

    /** A recheck result: still different (counted under its class now) or resolved (transient, under its first class). */
    void rechecked(Suspect suspect, Finding now) {
        if (now.difference().isMismatch()) {
            mismatchCounters.get(key(now.difference(), suspect.fromOld())).increment();
            long n = mismatches.get(now.difference()).incrementAndGet();
            if (n <= EXAMPLES_PER_CLASS) {
                log.warn("parity mismatch {} (first seen as {}, drawn from {}): user={} postgres={} scylla={}",
                        label(now.difference()), label(suspect.first()), side(suspect.fromOld()), now.userId(),
                        now.old().orElse(null), now.neu().orElse(null));
            }
        } else {
            transientCounters.get(key(suspect.first(), suspect.fromOld())).increment();
            transients.incrementAndGet();
        }
    }

    /**
     * Rechecks these suspects (one read of each key, whatever the number of suspects for it) and gives EVERY suspect
     * an outcome. A key can be a suspect twice: the sampler can draw it from both stores in one round.
     */
    void recheck(ParityComparer comparer, List<Suspect> due) {
        Map<String, List<Suspect>> byKey = due.stream().collect(Collectors.groupingBy(Suspect::userId,
                LinkedHashMap::new, Collectors.toList()));
        for (Finding now : comparer.recheck(byKey.keySet())) {
            byKey.get(now.userId()).forEach(suspect -> rechecked(suspect, now));
        }
    }

    void uncheckedSuspect() {
        uncheckedCounter.increment();
        unchecked.incrementAndGet();
    }

    long keysOld() {
        return keysOld.get();
    }

    long keysNew() {
        return keysNew.get();
    }

    long suspects(Difference d) {
        return suspects.get(d).get();
    }

    long mismatches(Difference d) {
        return mismatches.get(d).get();
    }

    long mismatchesTotal() {
        return mismatches.values().stream().mapToLong(AtomicLong::get).sum();
    }

    long transients() {
        return transients.get();
    }

    long unchecked() {
        return unchecked.get();
    }

    /** {@code missing_in_new=1 stale_in_new=0 ...} for the RESULT line. */
    String byClass(Map<Difference, AtomicLong> counts) {
        return counts.entrySet().stream().map(e -> label(e.getKey()) + "=" + e.getValue().get())
                .collect(Collectors.joining(" "));
    }

    String suspectsByClass() {
        return byClass(suspects);
    }

    String mismatchesByClass() {
        return byClass(mismatches);
    }
}
