package com.platform1.discount.experiment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import com.platform1.discount.rules.DiscountRuleDefinition;
import com.platform1.discount.rules.RuleCatalog;
import com.platform1.discount.rules.RulesEngine;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The RUNNING experiment, if any, served from the JVM and refreshed in the background (like the rule cache: the hot
 * path never waits for the database, and a failed refresh keeps the previous definition).
 *
 * <p>Fail closed on bad config: a row that does not parse, has an unknown field, overrides a rule that does not
 * exist, or makes a rule's params invalid is NOT served. It is logged and counted as {@code experiments.invalid}, and
 * users get the normal (control) prices. A broken experiment must never turn into errors for real users.
 *
 * <p>Fail open on an outage: if the very first load fails, {@link #running()} returns empty (counted as
 * {@code experiments.load.failures}) instead of failing the evaluate call.
 */
@Component
public class ExperimentCatalog {

    private static final Logger log = LoggerFactory.getLogger(ExperimentCatalog.class);
    private static final String KEY = "running";

    /** Strict on purpose: a typo such as "overides" must be an error, not an experiment that silently does nothing. */
    private record VariantJson(String name, Integer weight, Map<String, Map<String, Object>> overrides) {}

    private final ExperimentRepository repository;
    private final RuleCatalog rules;
    private final RulesEngine engine;
    private final MeterRegistry metrics;
    private final ObjectReader variantsReader;
    private final LoadingCache<String, Optional<Experiment>> cache;

    @Autowired
    public ExperimentCatalog(ExperimentRepository repository, RuleCatalog rules, RulesEngine engine,
                             ObjectMapper json, MeterRegistry metrics, ExperimentProperties props) {
        this(repository, rules, engine, json, metrics, props, Ticker.systemTicker(), null);
    }

    /** Test seam: a controllable clock and executor make refresh behaviour deterministic. */
    ExperimentCatalog(ExperimentRepository repository, RuleCatalog rules, RulesEngine engine, ObjectMapper json,
                      MeterRegistry metrics, ExperimentProperties props, Ticker ticker, Executor executor) {
        this.repository = repository;
        this.rules = rules;
        this.engine = engine;
        this.metrics = metrics;
        this.variantsReader = json.readerFor(new TypeReference<List<VariantJson>>() {})
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        Caffeine<Object, Object> builder = Caffeine.newBuilder().refreshAfterWrite(props.refreshAfter()).ticker(ticker);
        if (executor != null) {
            builder.executor(executor);
        }
        this.cache = builder.build(key -> load());
    }

    public Optional<Experiment> running() {
        try {
            return cache.get(KEY);
        } catch (RuntimeException e) {
            metrics.counter("experiments.load.failures").increment();
            log.warn("Could not load experiments; serving without one", e);
            return Optional.empty();
        }
    }

    /**
     * Drops the cached definition so the next call reloads it. For whoever changes experiments on this instance
     * (tests today; an admin API would call it too). Other instances still converge within {@code refresh-after}.
     */
    public void invalidate() {
        cache.invalidateAll();
    }

    /** Throws on a database error (so a refresh keeps the old value); returns empty for an invalid definition. */
    private Optional<Experiment> load() {
        List<ExperimentRepository.Row> rows = repository.findRunning();
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        // experiments_one_running_idx (V5) guarantees at most one row.
        ExperimentRepository.Row row = rows.get(0);
        List<DiscountRuleDefinition> currentRules = rules.allRules();
        try {
            Experiment experiment = parse(row);
            validateOverrides(experiment, currentRules);
            return Optional.of(experiment);
        } catch (JsonProcessingException | RuntimeException e) {
            metrics.counter("experiments.invalid", "experiment", row.experimentId()).increment();
            log.error("Experiment {} is invalid and will not be served: {}", row.experimentId(), e.getMessage());
            return Optional.empty();
        }
    }

    private Experiment parse(ExperimentRepository.Row row) throws JsonProcessingException {
        List<VariantJson> raw = variantsReader.readValue(row.variantsJson());
        if (raw == null) {
            throw new IllegalArgumentException("variants must be a JSON array");
        }
        List<Variant> variants = raw.stream().map(v -> {
            if (v == null || v.weight() == null) {
                throw new IllegalArgumentException("every variant needs a name and a weight");
            }
            return new Variant(v.name(), v.weight(), v.overrides());
        }).toList();
        return new Experiment(row.experimentId(), row.name(), variants, row.trafficPct(),
                ExperimentStatus.valueOf(row.status()));
    }

    private void validateOverrides(Experiment experiment, List<DiscountRuleDefinition> currentRules) {
        Map<String, DiscountRuleDefinition> byId = currentRules.stream()
                .collect(Collectors.toMap(DiscountRuleDefinition::ruleId, Function.identity()));
        for (Variant variant : experiment.variants()) {
            for (String ruleId : variant.overrides().keySet()) {
                if (!byId.containsKey(ruleId)) {
                    throw new IllegalArgumentException("variant " + variant.name() + " overrides unknown rule " + ruleId);
                }
            }
            variant.applyTo(currentRules).stream()
                    .filter(r -> variant.overrides().containsKey(r.ruleId()))
                    .forEach(engine::validate);
        }
    }
}
