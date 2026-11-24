package com.platform1.discount.experiment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntBiFunction;
import org.junit.jupiter.api.Test;

/**
 * EXPERIMENT, not part of the default build. Run explicitly:
 *   mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BucketingExperiment
 * It does NOT assert: it measures, on 100,000 SYNTHETIC sequential user IDs ("user-000000" ...), what goes wrong with
 * a weak hash ({@code String.hashCode}) or a naive allocation, compared with what the service uses. Output lines start
 * with "EXPERIMENT bucketing" and are written to target/experiments/bucketing.csv. p-values for the chi-square
 * statistics are computed afterwards with analysis/ab_analysis.py's chi2_sf (df is printed).
 */
class BucketingExperiment {

    private static final int USERS = 100_000;
    private static final ToIntBiFunction<String, String> MURMUR3 = Bucketing::bucket;
    private static final ToIntBiFunction<String, String> STRING_HASHCODE =
            (u, e) -> Math.floorMod((u + Bucketing.SEPARATOR + e).hashCode(), Bucketing.BUCKETS);

    private final List<String> csv = new ArrayList<>(List.of("measure,hash,value,detail"));

    private static String user(int i) {
        return String.format("user-%06d", i);
    }

    @Test
    void measure() throws IOException {
        for (var hash : List.of(new Named("murmur3", MURMUR3), new Named("string-hashcode", STRING_HASHCODE))) {
            uniformity(hash);
            cohortDrift(hash);
            crossExperiment(hash);
        }
        ramp();
        Path out = Path.of("target/experiments/bucketing.csv");
        Files.createDirectories(out.getParent());
        Files.write(out, csv, StandardCharsets.UTF_8);
    }

    private record Named(String name, ToIntBiFunction<String, String> fn) {}

    /** Chi-square of the 100-bucket histogram against uniform (df = 99). */
    private void uniformity(Named hash) {
        int[] counts = new int[Bucketing.BUCKETS];
        for (int i = 0; i < USERS; i++) {
            counts[hash.fn().applyAsInt(user(i), "exp-a")]++;
        }
        double expected = USERS / (double) Bucketing.BUCKETS, chi2 = 0;
        int min = Integer.MAX_VALUE, max = 0;
        for (int c : counts) {
            chi2 += (c - expected) * (c - expected) / expected;
            min = Math.min(min, c);
            max = Math.max(max, c);
        }
        emit("uniformity_chi2_df99", hash.name(), chi2, "min=" + min + " max=" + max + " expected=" + expected);
    }

    /** Treatment share (buckets 50-99) per block of 10,000 consecutive IDs: does assignment follow signup order? */
    private void cohortDrift(Named hash) {
        StringBuilder shares = new StringBuilder();
        double worst = 0;
        for (int block = 0; block < 10; block++) {
            int treated = 0;
            for (int i = block * 10_000; i < (block + 1) * 10_000; i++) {
                treated += hash.fn().applyAsInt(user(i), "exp-a") >= 50 ? 1 : 0;
            }
            double share = treated / 10_000.0;
            worst = Math.max(worst, Math.abs(share - 0.5));
            shares.append(block == 0 ? "" : " ").append(String.format("%.4f", share));
        }
        emit("cohort_max_abs_deviation_from_0.5", hash.name(), worst, "treatment share per 10k block: " + shares);
    }

    /** Same users, two experiments, 50/50 each: share placed in the same arm (independent = 0.5). */
    private void crossExperiment(Named hash) {
        int same = 0;
        for (int i = 0; i < USERS; i++) {
            boolean a = hash.fn().applyAsInt(user(i), "exp-a") >= 50;
            boolean b = hash.fn().applyAsInt(user(i), "exp-b") >= 50;
            same += a == b ? 1 : 0;
        }
        emit("cross_experiment_same_arm_share", hash.name(), same / (double) USERS, "exp-a vs exp-b, 50/50 each");
    }

    /** 50/50 ramp 10% -> 20% -> 50% -> 100% with Murmur3 buckets: users already enrolled who switch variant. */
    private void ramp() {
        int[] steps = {10, 20, 50, 100};
        for (String allocation : List.of("ramp-stable-ranges", "naive-split-of-enrolled")) {
            for (int s = 1; s < steps.length; s++) {
                int before = steps[s - 1], after = steps[s], enrolled = 0, switched = 0;
                for (int i = 0; i < USERS; i++) {
                    int b = Bucketing.bucket(user(i), "exp-a");
                    String v1 = variant(allocation, b, before), v2 = variant(allocation, b, after);
                    if (v1 != null) {
                        enrolled++;
                        switched += v1.equals(v2) ? 0 : 1;
                    }
                }
                emit("ramp_switched_share", allocation, enrolled == 0 ? 0 : switched / (double) enrolled,
                        before + "%->" + after + "% enrolled_before=" + enrolled + " switched=" + switched);
            }
        }
    }

    private static String variant(String allocation, int bucket, int traffic) {
        if (allocation.equals("ramp-stable-ranges")) {
            Experiment e = new Experiment("exp-a", "ramp", List.of(Variant.control("control", 50),
                    Variant.control("treatment", 50)), traffic, ExperimentStatus.RUNNING);
            return e.variantForBucket(bucket).map(Variant::name).orElse(null);
        }
        // Naive: enrolled if bucket < traffic, then the enrolled buckets are split by weight.
        if (bucket >= traffic) {
            return null;
        }
        return bucket < traffic * 50 / 100 ? "control" : "treatment";
    }

    private void emit(String measure, String hash, double value, String detail) {
        System.out.printf("EXPERIMENT bucketing %s %s=%.6f (%s)%n", measure, hash, value, detail);
        csv.add(measure + "," + hash + "," + value + ",\"" + detail + "\"");
    }
}
