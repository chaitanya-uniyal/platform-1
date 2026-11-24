package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExperimentTest {

    private static Experiment fiftyFifty(int traffic) {
        return new Experiment("exp", "first order level", List.of(Variant.control("control", 50),
                new Variant("treatment", 50, Map.of("first-order-default", Map.of("percent", 25)))),
                traffic, ExperimentStatus.RUNNING);
    }

    private static String variantAt(Experiment e, int bucket) {
        return e.variantForBucket(bucket).map(Variant::name).orElse("-");
    }

    @Test
    void tenPercentTrafficOwnsTheFirstBucketsOfEachRange() {
        Experiment e = fiftyFifty(10);
        assertThat(IntStream.range(0, 5).mapToObj(b -> variantAt(e, b))).containsOnly("control");
        assertThat(IntStream.range(50, 55).mapToObj(b -> variantAt(e, b))).containsOnly("treatment");
        assertThat(IntStream.range(5, 50).mapToObj(b -> variantAt(e, b))).containsOnly("-");
        assertThat(IntStream.range(55, 100).mapToObj(b -> variantAt(e, b))).containsOnly("-");
        assertThat(e.bucketsPerVariant()).containsExactly(Map.entry("control", 5), Map.entry("treatment", 5));
    }

    @Test
    void fullTrafficCoversEveryBucket() {
        Experiment e = fiftyFifty(100);
        assertThat(IntStream.range(0, 100).mapToObj(b -> variantAt(e, b))).doesNotContain("-");
    }

    @Test
    void rampingTrafficNeverMovesAnEnrolledBucketToAnotherVariant() {
        int pairsChecked = 0;
        for (int low = 1; low <= 100; low++) {
            for (int high = low; high <= 100; high++) {
                Experiment before = threeWay(low), after = threeWay(high);
                if (before == null || after == null) {
                    continue;
                }
                for (int b = 0; b < 100; b++) {
                    Optional<Variant> v = before.variantForBucket(b);
                    if (v.isPresent()) {
                        assertThat(after.variantForBucket(b)).as("bucket %d, %d%% -> %d%%", b, low, high).contains(v.get());
                    }
                }
                pairsChecked++;
            }
        }
        assertThat(pairsChecked).isGreaterThan(4000);   // every valid (low, high) traffic pair, not a vacuous pass
    }

    /** 34/33/33 split; null where a variant would get no bucket (rejected by validation). */
    private static Experiment threeWay(int traffic) {
        try {
            return new Experiment("e3", "three", List.of(Variant.control("a", 34), Variant.control("b", 33),
                    Variant.control("c", 33)), traffic, ExperimentStatus.RUNNING);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Test
    void effectiveSplitIsTheFlooredBucketCountNotTheNominalWeight() {
        assertThat(threeWay(50).bucketsPerVariant())
                .containsExactly(Map.entry("a", 17), Map.entry("b", 16), Map.entry("c", 16));
    }

    @Test
    void zeroTrafficEnrollsNobody() {
        Experiment e = fiftyFifty(0);
        assertThat(IntStream.range(0, 100).mapToObj(b -> variantAt(e, b))).containsOnly("-");
    }

    @Test
    void assignUsesTheUsersBucket() {
        Experiment e = new Experiment("first-order-pct", "n", List.of(Variant.control("control", 50),
                Variant.control("treatment", 50)), 100, ExperimentStatus.RUNNING);
        // bucket("user-42", "first-order-pct") = 77 (BucketingTest), which is in treatment's range 50-99
        assertThat(e.assign("user-42")).map(Variant::name).contains("treatment");
    }

    @Test
    void rejectsWeightsThatDoNotSumTo100() {
        assertThatThrownBy(() -> new Experiment("x", "n", List.of(Variant.control("a", 50), Variant.control("b", 40)),
                100, ExperimentStatus.RUNNING)).hasMessageContaining("sum to 100");
    }

    @Test
    void rejectsAVariantThatWouldGetNoBuckets() {
        assertThatThrownBy(() -> new Experiment("x", "n", List.of(Variant.control("a", 1), Variant.control("b", 99)),
                50, ExperimentStatus.RUNNING)).hasMessageContaining("gets no buckets");
    }

    @Test
    void rejectsDuplicateNamesAndASingleVariant() {
        assertThatThrownBy(() -> new Experiment("x", "n", List.of(Variant.control("a", 50), Variant.control("a", 50)),
                100, ExperimentStatus.RUNNING)).hasMessageContaining("repeats");
        assertThatThrownBy(() -> new Experiment("x", "n", List.of(Variant.control("a", 100)),
                100, ExperimentStatus.RUNNING)).hasMessageContaining("at least 2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"has|pipe", "has space", ""})
    void rejectsIdsOutsideTheAlphabet(String id) {
        assertThatThrownBy(() -> new Experiment(id, "n", List.of(Variant.control("a", 50), Variant.control("b", 50)),
                100, ExperimentStatus.RUNNING)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Variant.control(id, 50)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsTrafficOutOfRangeAndEmptyOverrides() {
        assertThatThrownBy(() -> fiftyFifty(101)).hasMessageContaining("traffic");
        assertThatThrownBy(() -> new Variant("t", 50, Map.of("rule", Map.of()))).hasMessageContaining("no params");
    }
}
