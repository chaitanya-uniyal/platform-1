package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.rules.CampaignOverrideRule;
import com.platform1.discount.rules.DiscountProperties;
import com.platform1.discount.rules.DiscountRuleDefinition;
import com.platform1.discount.rules.FirstOrderRule;
import com.platform1.discount.rules.RepeatTierRule;
import com.platform1.discount.rules.RuleType;
import com.platform1.discount.rules.RulesEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

class ExperimentCatalogTest {

    private static final String VALID = """
            [{"name":"control","weight":50},
             {"name":"treatment","weight":50,"overrides":{"first-order-default":{"percent":25}}}]""";

    private final ExperimentRepository repo = mock(ExperimentRepository.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final AtomicLong nanos = new AtomicLong();
    private final List<Runnable> queued = new ArrayList<>();
    private final RulesEngine engine = new RulesEngine(
            List.of(new CampaignOverrideRule(), new FirstOrderRule(), new RepeatTierRule()),
            new DiscountProperties(new BigDecimal("50")));
    private final List<DiscountRuleDefinition> rules = List.of(
            new DiscountRuleDefinition("campaign-demo", RuleType.CAMPAIGN_OVERRIDE,
                    Map.of("percent", 30, "productIds", List.of("promo-sku-1")), 10, null, null, true),
            new DiscountRuleDefinition("first-order-default", RuleType.FIRST_ORDER, Map.of("percent", 20), 10,
                    null, null, true));
    private final ExperimentCatalog catalog = new ExperimentCatalog(repo, () -> rules, engine, new ObjectMapper(),
            metrics, new ExperimentProperties(Duration.ofSeconds(30), null), nanos::get, queued::add);

    private static ExperimentRepository.Row row(String variants) {
        return new ExperimentRepository.Row("exp-1", "first order level", variants, 100, "RUNNING");
    }

    private double invalidCount() {
        var c = metrics.find("experiments.invalid").counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void servesAValidRunningExperiment() {
        when(repo.findRunning()).thenReturn(List.of(row(VALID)));
        Experiment e = catalog.running().orElseThrow();
        assertThat(e.variants()).extracting(Variant::name).containsExactly("control", "treatment");
        assertThat(e.variants().get(1).overrides()).containsKey("first-order-default");
    }

    @Test
    void servesNothingWhenNoExperimentRuns() {
        when(repo.findRunning()).thenReturn(List.of());
        assertThat(catalog.running()).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        // a typo in a field name: without FAIL_ON_UNKNOWN_PROPERTIES this would silently be a no-op treatment
        "[{\"name\":\"control\",\"weight\":50},{\"name\":\"t\",\"weight\":50,\"overides\":{\"first-order-default\":{\"percent\":25}}}]",
        // an override value that would fail at evaluation time for every user in the variant
        "[{\"name\":\"control\",\"weight\":50},{\"name\":\"t\",\"weight\":50,\"overrides\":{\"campaign-demo\":{\"percent\":\"35%\"}}}]",
        // an override for a rule that does not exist
        "[{\"name\":\"control\",\"weight\":50},{\"name\":\"t\",\"weight\":50,\"overrides\":{\"no-such-rule\":{\"percent\":25}}}]",
        // an unknown param key
        "[{\"name\":\"control\",\"weight\":50},{\"name\":\"t\",\"weight\":50,\"overrides\":{\"first-order-default\":{\"pct\":25}}}]",
        // weights that do not sum to 100, a missing weight, a null param value, not an array, not JSON
        "[{\"name\":\"control\",\"weight\":50},{\"name\":\"t\",\"weight\":60}]",
        "[{\"name\":\"control\",\"weight\":50},{\"name\":\"t\"}]",
        "[{\"name\":\"control\",\"weight\":50},{\"name\":\"t\",\"weight\":50,\"overrides\":{\"first-order-default\":{\"percent\":null}}}]",
        "{\"name\":\"control\"}",
        "not json"
    })
    void refusesAnInvalidDefinitionAndCountsIt(String variants) {
        when(repo.findRunning()).thenReturn(List.of(row(variants)));
        assertThat(catalog.running()).isEmpty();
        assertThat(invalidCount()).isEqualTo(1);
    }

    @Test
    void aFailedRefreshKeepsServingThePreviousDefinition() {
        when(repo.findRunning()).thenReturn(List.of(row(VALID)));
        assertThat(catalog.running()).isPresent();

        when(repo.findRunning()).thenThrow(new DataAccessResourceFailureException("db down"));
        nanos.addAndGet(Duration.ofSeconds(31).toNanos());
        assertThat(catalog.running()).isPresent();        // stale value served, refresh queued
        queued.forEach(Runnable::run);                    // the refresh fails...
        assertThat(catalog.running()).isPresent();        // ...and the old definition is kept
        // Review finding P5: the failed refresh is visible, and so is how stale the definition is.
        assertThat(metrics.counter("experiments.load.failures").count()).isEqualTo(1);
        assertThat(metrics.get("experiments.definition.age").gauge().value()).isEqualTo(31.0);
    }

    @Test
    void aFailedFirstLoadServesNoExperimentInsteadOfFailingTheRequest() {
        when(repo.findRunning()).thenThrow(new DataAccessResourceFailureException("db down"))
                .thenReturn(List.of(row(VALID)));
        assertThat(catalog.running()).isEmpty();
        assertThat(metrics.counter("experiments.unavailable").count()).isEqualTo(1);
        assertThat(metrics.counter("experiments.load.failures").count()).isEqualTo(1);
        assertThat(metrics.get("experiments.definition.age").gauge().value()).isNaN();   // never loaded yet
        assertThat(catalog.running()).isPresent();        // not cached as "absent": the next call retries
        assertThat(metrics.get("experiments.definition.age").gauge().value()).isZero();
    }

    @Test
    void harmlessExtraKeysOnTheBaseRuleDoNotStopTheExperiment() {
        // Review finding C5: the base rule carries a key the rule never reads. Only the override is checked for typos.
        List<DiscountRuleDefinition> edited = List.of(new DiscountRuleDefinition("first-order-default",
                RuleType.FIRST_ORDER, Map.of("percent", 20, "note", "edited by product"), 10, null, null, true));
        ExperimentCatalog withEditedRule = new ExperimentCatalog(repo, () -> edited, engine, new ObjectMapper(),
                metrics, new ExperimentProperties(Duration.ofSeconds(30), null), nanos::get, queued::add);
        when(repo.findRunning()).thenReturn(List.of(row(VALID)));
        assertThat(withEditedRule.running()).isPresent();
    }

    @Test
    void invalidateForcesAReload() {
        when(repo.findRunning()).thenReturn(List.of(row(VALID))).thenReturn(List.of());
        assertThat(catalog.running()).isPresent();
        catalog.invalidate();
        assertThat(catalog.running()).isEmpty();
    }
}
