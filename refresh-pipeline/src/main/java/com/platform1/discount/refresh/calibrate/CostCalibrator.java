package com.platform1.discount.refresh.calibrate;

import com.platform1.discount.refresh.calibrate.LeastSquares.Point;
import com.platform1.discount.refresh.plan.CostModel;
import com.platform1.discount.refresh.plan.CostModelStore;
import com.platform1.discount.refresh.plan.PlanStrategy;
import com.platform1.discount.refresh.plan.ShardPlanner;
import com.platform1.discount.refresh.plan.ShardSpec;
import com.platform1.discount.refresh.plan.UserCostReader;
import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.RangeWork;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Measures what processing costs, so shards can be sized by work instead of by user count.
 *
 * <ol>
 *   <li>Cut the key space into {@code candidateRanges} ranges of equal user count (one pass over the history).</li>
 *   <li>Pick {@code sampleRanges} ranges evenly spaced over the key space (typical users; 1, 2 or 4 candidates
 *       merged, so user counts differ) plus the
 *       {@code heavyRanges} with the most orders (they hold the heavy users, and without them the per-order cost would
 *       be measured only over small counts).</li>
 *   <li>Process {@code warmupRanges} of the samples once and discard the timing, then process every sample for real
 *       (read, recompute, write, commit: the work a shard does) and time it.</li>
 *   <li>Fit {@code time = c0 + a * users + b * orders} by least squares; refuse a model with a non-positive a or b.</li>
 * </ol>
 * The writes are real and idempotent: since Phase 5 a range writes only rows it changes, so on current data the cost
 * measured is mostly read and recompute; they run only under OLD_ONLY.
 */
public final class CostCalibrator {

    private static final Logger log = LoggerFactory.getLogger(CostCalibrator.class);
    /** Placeholder for cutting candidates by user count; the estimates it gives are not used. */
    private static final CostModel COUNT_ONLY = new CostModel(0, 0, 1, 1);

    /** The result: the stored model, its fit, and every measured sample (for the data file). */
    public record Calibration(CostModel model, LeastSquares.Fit fit, List<Sample> samples) {
    }

    /** One measured range. */
    public record Sample(ShardSpec range, RangeResult result) {
    }

    private final UserCostReader users;
    private final RangeWork processor;
    private final CostModelStore store;

    public CostCalibrator(UserCostReader users, RangeWork processor, CostModelStore store) {
        this.users = users;
        this.processor = processor;
        this.store = store;
    }

    public Calibration calibrate(CalibrateProperties p) {
        UserCostReader.Totals totals = users.totals();
        double target = ShardPlanner.targetFor(PlanStrategy.EQUAL_USERS, COUNT_ONLY, totals.users(), totals.orders(),
                p.candidateRanges());
        List<ShardSpec> candidates = users.withUsers(
                it -> ShardPlanner.plan(it, COUNT_ONLY, PlanStrategy.EQUAL_USERS, target));
        List<ShardSpec> chosen = choose(candidates, p.sampleRanges(), p.heavyRanges());
        log.info("calibrate: {} users, {} orders, {} candidate ranges, {} chosen ({} evenly spaced, up to {} heavy)",
                totals.users(), totals.orders(), candidates.size(), chosen.size(), p.sampleRanges(), p.heavyRanges());

        for (int i = 0; i < Math.min(p.warmupRanges(), chosen.size()); i++) {
            ShardSpec r = chosen.get(i);
            processor.process(r.startKey(), r.endKey());
        }
        List<Sample> samples = new ArrayList<>();
        List<Point> points = new ArrayList<>();
        long sampleUsers = 0;
        long sampleOrders = 0;
        for (ShardSpec r : chosen) {
            RangeResult result = processor.process(r.startKey(), r.endKey());
            samples.add(new Sample(r, result));
            points.add(new Point(result.users(), result.orders(), result.totalMicros()));
            sampleUsers += result.users();
            sampleOrders += result.orders();
            log.info("SAMPLE range={} users={} orders={} total_us={} write_us={}", r.shardNo(), result.users(),
                    result.orders(), result.totalMicros(), result.writeNanos() / 1_000);
        }
        LeastSquares.Fit fit = LeastSquares.fit(points);
        if (!(fit.b1() > 0) || !(fit.b2() > 0)) {
            throw new IllegalStateException("calibration rejected: per-user " + fit.b1() + " us, per-order " + fit.b2()
                    + " us (both must be positive; R2 " + fit.rSquared() + "): too few or too noisy samples");
        }
        CostModel model = store.save(fit, samples.size(), sampleUsers, sampleOrders);
        return new Calibration(model, fit, List.copyOf(samples));
    }

    /**
     * Evenly spaced samples, then the heaviest candidates; in key order (the order they are processed).
     *
     * <p>The evenly spaced samples cycle through 1, 2 and 4 consecutive candidates merged into one range. Candidates
     * have EQUAL user counts, so single candidates alone would make the "users" column a constant: least squares could
     * not tell the per-range cost from the per-user cost (I3a Phase 2: the first fit test was refused as dependent).
     */
    static List<ShardSpec> choose(List<ShardSpec> candidates, int sampleRanges, int heavyRanges) {
        Map<String, ShardSpec> chosen = new TreeMap<>();   // key: first candidate, then size; keeps key order
        for (int i = 0; i < sampleRanges; i++) {
            int first = (int) ((long) i * candidates.size() / sampleRanges);
            int size = Math.min(1 << (i % 3), candidates.size() - first);
            add(chosen, candidates.subList(first, first + size));
        }
        candidates.stream()
                .sorted(Comparator.comparingLong(ShardSpec::orders).reversed())
                .limit(heavyRanges)
                .forEach(c -> add(chosen, List.of(c)));
        return List.copyOf(chosen.values());
    }

    /** Consecutive candidates as one range: from the first's start to the last's end. */
    private static void add(Map<String, ShardSpec> chosen, List<ShardSpec> run) {
        ShardSpec first = run.get(0);
        ShardSpec last = run.get(run.size() - 1);
        long users = run.stream().mapToLong(ShardSpec::users).sum();
        long orders = run.stream().mapToLong(ShardSpec::orders).sum();
        chosen.putIfAbsent(String.format("%09d-%03d", first.shardNo(), run.size()),
                new ShardSpec(first.shardNo(), first.startKey(), last.endKey(), users, orders, 0));
    }
}
