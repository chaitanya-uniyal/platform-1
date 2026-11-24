package com.platform1.discount.rollout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.RepeatTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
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
        var c = metrics.find("discount.shadow.mismatch").tag("reason", reason).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void agreeingPathsAreCountedAsAComparisonOnly() {
        Entitlement e = ent(false, RepeatTier.BRONZE);
        direct.submit("u1", e, price(e), () -> ent(false, RepeatTier.BRONZE), ShadowComparatorTest::price);
        assertThat(metrics.counter("discount.shadow.comparisons").count()).isEqualTo(1);
        assertThat(metrics.find("discount.shadow.mismatch").counters()).isEmpty();
    }

    @Test
    void aDisagreementNamesTheEntitlementFieldThatDiffers() {
        Entitlement legacy = ent(false, RepeatTier.BRONZE);
        direct.submit("u1", legacy, price(legacy), () -> ent(true, RepeatTier.NONE), ShadowComparatorTest::price);
        assertThat(mismatches("first_order")).isEqualTo(1);

        Entitlement silver = ent(false, RepeatTier.SILVER);
        direct.submit("u1", silver, List.of("10%"), () -> ent(false, RepeatTier.BRONZE), ShadowComparatorTest::price);
        assertThat(mismatches("repeat_tier")).isEqualTo(1);

        direct.submit("u1", legacy, List.of("7%"), () -> ent(false, RepeatTier.BRONZE), ShadowComparatorTest::price);
        assertThat(mismatches("price")).isEqualTo(1);   // same entitlement, different answer
    }

    @Test
    void aFailingShadowIsCountedAndNeverReachesTheCaller() {
        Entitlement e = ent(false, RepeatTier.BRONZE);
        assertThatCode(() -> direct.submit("u1", e, price(e), () -> {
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
        assertThatCode(() -> saturated.submit("u1", e, price(e), () -> e, ShadowComparatorTest::price))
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
            async.submit("u1", e, price(e), () -> {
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
