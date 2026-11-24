package com.platform1.discount.experiment;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An A/B test definition (the {@code experiments} row) and its allocation of the 100 buckets.
 *
 * <p><b>Ramp-stable allocation.</b> Variant {@code i} owns the buckets
 * {@code [start_i, start_i + floor(weight_i * trafficPct / 100))}, where {@code start_i} is the sum of the weights
 * before it. Example, 50/50 at 10% traffic: control owns 0-4, treatment owns 50-54; at 100% traffic control owns
 * 0-49 and treatment 50-99. Raising {@code trafficPct} only ever adds buckets to each range, so a user who is already
 * in the experiment never switches variant during a ramp. (The naive alternative, "enrolled if bucket &lt; traffic,
 * then split the enrolled buckets by weight", reshuffles users on every ramp step and mixes their exposures.)
 *
 * <p>The floor means the effective split can differ slightly from the weights (34/33/33 at 50% gives 17/16/16
 * buckets). {@link #bucketsPerVariant()} is the split users really get, and it is what the sample-ratio-mismatch
 * check must compare against.
 *
 * <p>Weights must not change while an experiment runs: that moves range boundaries and reassigns users. Changing the
 * split means a new experiment ID.
 */
public record Experiment(String experimentId, String name, List<Variant> variants, int trafficPct,
                         ExperimentStatus status) {

    /** Same alphabet as the API's IDs; it excludes {@link Bucketing#SEPARATOR}, which keeps the hash key unambiguous. */
    static final String ID_PATTERN = "[A-Za-z0-9._:-]{1,64}";

    public Experiment {
        if (experimentId == null || !experimentId.matches(ID_PATTERN)) {
            throw new IllegalArgumentException("experiment id must match " + ID_PATTERN + ": " + experimentId);
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("experiment " + experimentId + " needs a name");
        }
        if (trafficPct < 0 || trafficPct > 100) {
            throw new IllegalArgumentException("experiment " + experimentId + " traffic must be 0-100: " + trafficPct);
        }
        if (status == null) {
            throw new IllegalArgumentException("experiment " + experimentId + " needs a status");
        }
        variants = List.copyOf(variants == null ? List.of() : variants);
        if (variants.size() < 2) {
            throw new IllegalArgumentException("experiment " + experimentId + " needs at least 2 variants");
        }
        var names = new HashSet<String>();
        int total = 0;
        for (Variant v : variants) {
            if (!names.add(v.name())) {
                throw new IllegalArgumentException("experiment " + experimentId + " repeats variant " + v.name());
            }
            total += v.weight();
        }
        if (total != 100) {
            throw new IllegalArgumentException("experiment " + experimentId + " weights must sum to 100: " + total);
        }
        if (trafficPct > 0) {
            for (Variant v : variants) {
                if (bucketsFor(v, trafficPct) == 0) {
                    throw new IllegalArgumentException("experiment " + experimentId + " variant " + v.name()
                            + " gets no buckets at " + trafficPct + "% traffic");
                }
            }
        }
    }

    /** The variant for this user, or empty if the user is outside the experiment's traffic. */
    public Optional<Variant> assign(String userId) {
        return variantForBucket(Bucketing.bucket(userId, experimentId));
    }

    Optional<Variant> variantForBucket(int bucket) {
        int start = 0;
        for (Variant v : variants) {
            if (bucket >= start && bucket < start + bucketsFor(v, trafficPct)) {
                return Optional.of(v);
            }
            start += v.weight();
        }
        return Optional.empty();
    }

    /** Variant name to the number of buckets it really owns, in variant order: the expected split for SRM checks. */
    public Map<String, Integer> bucketsPerVariant() {
        Map<String, Integer> split = new LinkedHashMap<>();
        variants.forEach(v -> split.put(v.name(), bucketsFor(v, trafficPct)));
        return split;
    }

    private static int bucketsFor(Variant v, int trafficPct) {
        return v.weight() * trafficPct / 100;
    }
}
