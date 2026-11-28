package com.platform1.discount.cache;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.rules.DiscountProperties;
import com.platform1.discount.rules.DiscountRuleDefinition;
import com.platform1.discount.rules.FirstOrderRule;
import com.platform1.discount.rules.RuleType;
import com.platform1.discount.rules.RulesEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CachedRuleCatalogTest {

    private final List<Runnable> queued = new ArrayList<>(); // stands in for the background refresh thread
    private final AtomicLong nanos = new AtomicLong();
    private final AtomicInteger loads = new AtomicInteger();
    private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
    private final AtomicReference<String> currentId = new AtomicReference<>("v1");

    private final CachedRuleCatalog catalog = new CachedRuleCatalog(
            () -> {
                loads.incrementAndGet();
                if (failure.get() != null) {
                    throw failure.get();
                }
                return List.of(new DiscountRuleDefinition(currentId.get(), RuleType.FIRST_ORDER,
                        Map.of("percent", 10), 1, null, null, true));
            },
            new RuleCacheProperties(Duration.ofSeconds(30)),
            rule -> { },
            new SimpleMeterRegistry(),
            nanos::get,
            queued::add); // refresh tasks wait until the test runs them, so ordering is deterministic

    /** Running a task can enqueue follow-up maintenance work, so drain a copy until the queue is empty. */
    private void runBackgroundTasks() {
        while (!queued.isEmpty()) {
            List<Runnable> batch = new ArrayList<>(queued);
            queued.clear();
            batch.forEach(Runnable::run);
        }
    }

    private String firstId() {
        return catalog.allRules().get(0).ruleId();
    }

    @Test
    void servesFromMemoryWithinTheRefreshWindow() {
        firstId();
        firstId();
        firstId();
        assertThat(loads).hasValue(1);
    }

    @Test
    void refreshReturnsTheOldValueFirstThenTheNewOne() {
        assertThat(firstId()).isEqualTo("v1");
        currentId.set("v2");
        nanos.addAndGet(Duration.ofSeconds(31).toNanos());

        assertThat(firstId()).isEqualTo("v1");  // the read that triggers the refresh is never blocked on it
        assertThat(loads).hasValue(1);          // the reload has been scheduled, not yet run
        runBackgroundTasks();          // the "background thread" finishes
        assertThat(loads).hasValue(2);
        assertThat(firstId()).isEqualTo("v2");  // subsequent reads see the refreshed rules
    }

    @Test
    void failedRefreshKeepsServingTheLastGoodRules() {
        assertThat(firstId()).isEqualTo("v1");
        failure.set(new IllegalStateException("db down"));
        nanos.addAndGet(Duration.ofSeconds(31).toNanos());

        assertThat(firstId()).isEqualTo("v1");
        runBackgroundTasks();          // the refresh runs and fails
        assertThat(loads).hasValue(2);
        assertThat(firstId()).isEqualTo("v1");  // still serving the last good rules, no exception reaches callers
    }
    @Test
    void anInvalidRuleIsNotServedAndIsCountedWhileTheValidOnesAre() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        RulesEngine engine = new RulesEngine(List.of(new FirstOrderRule()), new DiscountProperties(null));
        var good = new DiscountRuleDefinition("good", RuleType.FIRST_ORDER, Map.of("percent", 10), 1, null, null, true);
        var bad = new DiscountRuleDefinition("bad", RuleType.FIRST_ORDER, Map.of("percent", "thirty"), 9, null, null, true);
        var badButDisabled = new DiscountRuleDefinition("off", RuleType.FIRST_ORDER, Map.of(), 1, null, null, false);
        var validating = new CachedRuleCatalog(() -> List.of(good, bad, badButDisabled),
                new RuleCacheProperties(Duration.ofSeconds(30)), engine::validate, metrics, nanos::get, queued::add);

        assertThat(validating.allRules()).extracting(DiscountRuleDefinition::ruleId).containsExactly("good", "off");
        assertThat(metrics.get("rules.invalid").gauge().value()).isEqualTo(1.0);
    }
}
