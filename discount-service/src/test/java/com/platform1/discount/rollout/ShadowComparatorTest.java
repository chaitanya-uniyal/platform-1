package com.platform1.discount.rollout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.RepeatTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class ShadowComparatorTest {

    private static final Instant T = Instant.parse("2026-11-24T10:00:00Z");
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final ShadowComparator direct = new ShadowComparator(Runnable::run, metrics);

    private static Entitlement ent(boolean firstOrder, RepeatTier tier) {
        return new Entitlement("u1", firstOrder, tier, 3, T);
    }

    /** Stand-in for pricing: the "price" is a function of the entitlement, like the real one. */
    private static List<String> price(Entitlement e) {
        return List.of(e.firstOrderEligible() ? "20%" : e.repeatTier() == RepeatTier.NONE ? "0%" : "5%");
    }

    private double mismatches(String reason) {
        return metrics.find("discount.shadow.mismatch").tag("reason", reason).counters().stream()
                .mapToDouble(c -> c.count()).sum();
    }

    private double mismatches(String reason, String cause) {
        var c = metrics.find("discount.shadow.mismatch").tag("reason", reason).tag("cause", cause).counter();
        return c == null ? -1 : c.count();
    }

    private double totalMismatches() {
        return metrics.find("discount.shadow.mismatch").counters().stream().mapToDouble(c -> c.count()).sum();
    }

    @Test
    void everyMismatchSeriesExistsAtZeroBeforeTheFirstEvent() {
        // Prometheus increase() cannot see the first increment of a series that first appears at 1.
        assertThat(metrics.find("discount.shadow.mismatch").counters()).hasSize(7);
        for (String reason : List.of("first_order", "repeat_tier")) {
            assertThat(mismatches(reason, "definition")).isZero();
            assertThat(mismatches(reason, "lag")).isZero();
            assertThat(mismatches(reason, "unexpected")).isZero();
        }
        assertThat(mismatches("price", "unexpected")).isZero();
    }

    @Test
    void agreeingPathsAreCountedAsAComparisonOnly() {
        Entitlement e = ent(false, RepeatTier.BRONZE);
        direct.submit("u1", e, e, price(e), () -> ent(false, RepeatTier.BRONZE), ShadowComparatorTest::price);
        assertThat(metrics.counter("discount.shadow.comparisons").count()).isEqualTo(1);
        assertThat(totalMismatches()).isZero();
    }

    @Test
    void aDisagreementNamesTheEntitlementFieldThatDiffers() {
        Entitlement legacy = ent(false, RepeatTier.BRONZE);
        direct.submit("u1", legacy, legacy, price(legacy), () -> ent(true, RepeatTier.NONE), ShadowComparatorTest::price);
        assertThat(mismatches("first_order")).isEqualTo(1);

        Entitlement silver = ent(false, RepeatTier.SILVER);
        direct.submit("u1", silver, silver, List.of("10%"), () -> ent(false, RepeatTier.BRONZE),
                ShadowComparatorTest::price);
        assertThat(mismatches("repeat_tier")).isEqualTo(1);

        direct.submit("u1", legacy, legacy, List.of("7%"), () -> ent(false, RepeatTier.BRONZE),
                ShadowComparatorTest::price);
        assertThat(mismatches("price", "unexpected")).isEqualTo(1);   // same entitlement, different answer
    }

    @Test
    void anEntitlementDisagreementCountsEvenWhenThisPagePricesTheSame() {
        // A campaign covering every item outranks first-order and tier rules: both entitlements price identically.
        Entitlement legacy = ent(false, RepeatTier.BRONZE);
        direct.submit("u1", legacy, legacy, List.of("30%"), () -> ent(true, RepeatTier.NONE), e -> List.of("30%"));
        assertThat(mismatches("first_order")).isEqualTo(1);
    }

    @Test
    void theCauseSaysWhetherTheCurrentDefinitionExplainsTheDisagreement() {
        Entitlement legacy = ent(false, RepeatTier.BRONZE);         // a cancelled order, counted by legacy
        Entitlement underAdr = ent(true, RepeatTier.NONE);          // ADR 0001: cancelled does not count
        direct.submit("u1", legacy, underAdr, price(legacy), () -> ent(true, RepeatTier.NONE),
                ShadowComparatorTest::price);
        assertThat(mismatches("first_order", "definition")).isEqualTo(1);

        // A PLACED order the precomputed path has not applied: no definition explains it.
        Entitlement placed = ent(false, RepeatTier.BRONZE);
        direct.submit("u1", placed, placed, price(placed), () -> ent(true, RepeatTier.NONE),
                ShadowComparatorTest::price);
        assertThat(mismatches("first_order", "unexpected")).isEqualTo(1);
    }

    @Test
    void aMismatchThePrecomputedPathCatchesUpOnIsLagNotABug() {
        Entitlement placed = ent(false, RepeatTier.BRONZE);         // the user's first order, just placed
        Deque<Entitlement> reads = new ArrayDeque<>(List.of(
                ent(true, RepeatTier.NONE),                         // first look: the Kafka event is not applied yet
                ent(false, RepeatTier.BRONZE)));                    // recheck: the consumer has caught up
        direct.submit("u1", placed, placed, price(placed), reads::pop, ShadowComparatorTest::price);

        assertThat(mismatches("first_order", "lag")).isEqualTo(1);
        assertThat(mismatches("first_order", "unexpected")).isZero();
    }

    @Test
    void theRecheckRunsLaterNotInline() {
        List<Runnable> later = new ArrayList<>();
        ShadowComparator deferred = new ShadowComparator(Runnable::run, later::add, metrics);
        Entitlement placed = ent(false, RepeatTier.BRONZE);
        deferred.submit("u1", placed, placed, price(placed), () -> ent(true, RepeatTier.NONE), ShadowComparatorTest::price);

        assertThat(totalMismatches()).isZero();                     // nothing decided yet
        assertThat(later).hasSize(1);
        later.get(0).run();
        assertThat(mismatches("first_order", "unexpected")).isEqualTo(1);
    }

    @Test
    void aComparisonIsCountedOnlyAfterItsMismatch() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        ShadowComparator async = new ShadowComparator(pool, metrics);
        Entitlement legacy = ent(false, RepeatTier.BRONZE);
        for (int i = 0; i < 200; i++) {
            async.submit("u1", legacy, legacy, price(legacy), () -> ent(true, RepeatTier.NONE),
                    ShadowComparatorTest::price);
        }
        // Whenever N comparisons are visible, at least N mismatches must be (every pair here disagrees).
        double seen;
        do {
            seen = metrics.counter("discount.shadow.comparisons").count();
            assertThat(totalMismatches()).isGreaterThanOrEqualTo(seen);
        } while (seen < 200);
        pool.shutdown();
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aFailingShadowIsCountedAndNeverReachesTheCaller() {
        Entitlement e = ent(false, RepeatTier.BRONZE);
        assertThatCode(() -> direct.submit("u1", e, e, price(e), () -> {
            throw new IllegalStateException("redis down");
        }, ShadowComparatorTest::price)).doesNotThrowAnyException();
        assertThat(metrics.counter("discount.shadow.errors").count()).isEqualTo(1);
        assertThat(metrics.counter("discount.shadow.comparisons").count()).isZero();
    }

    @Test
    void aFullQueueSkipsTheComparisonInsteadOfBlocking() {
        ShadowComparator saturated = new ShadowComparator(r -> {
            throw new java.util.concurrent.RejectedExecutionException("full");
        }, metrics);
        Entitlement e = ent(false, RepeatTier.BRONZE);
        assertThatCode(() -> saturated.submit("u1", e, e, price(e), () -> e, ShadowComparatorTest::price))
                .doesNotThrowAnyException();
        assertThat(metrics.counter("discount.shadow.skipped").count()).isEqualTo(1);
    }

    @Test
    void theCorrelationIdFollowsTheComparisonToItsThread() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        ShadowComparator async = new ShadowComparator(pool, metrics);
        AtomicReference<String> seen = new AtomicReference<>();
        MDC.put("correlationId", "req-42");
        try {
            Entitlement e = ent(false, RepeatTier.BRONZE);
            async.submit("u1", e, e, price(e), () -> {
                seen.set(MDC.get("correlationId"));
                return e;
            }, ShadowComparatorTest::price);
        } finally {
            MDC.clear();
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(seen.get()).isEqualTo("req-42");
    }
}
