package com.platform1.discount.api;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementReader;
import com.platform1.discount.experiment.ExperimentService;
import com.platform1.discount.rules.AppliedDiscount;
import com.platform1.discount.rules.DiscountRuleDefinition;
import com.platform1.discount.rules.EvaluationContext;
import com.platform1.discount.rules.Pricing;
import com.platform1.discount.rules.RuleCatalog;
import com.platform1.discount.rules.RulesEngine;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class EvaluationService {

    private final EntitlementReader entitlements;
    private final RuleCatalog catalog;
    private final RulesEngine engine;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final ExperimentService experiments;
    private final Timer latency;

    public EvaluationService(EntitlementReader entitlements, RuleCatalog catalog, RulesEngine engine,
                             ExperimentService experiments, MeterRegistry metrics, Clock clock) {
        this.entitlements = entitlements;
        this.catalog = catalog;
        this.engine = engine;
        this.experiments = experiments;
        this.metrics = metrics;
        this.clock = clock;
        // Percentile histogram so Prometheus can compute p95/p99 across instances (Phase 8).
        this.latency = Timer.builder("discount.evaluate").publishPercentileHistogram().register(metrics);
    }

    public EvaluateResponse evaluate(EvaluateRequest request) {
        return latency.record(() -> doEvaluate(request));
    }

    private EvaluateResponse doEvaluate(EvaluateRequest request) {
        Instant now = clock.instant();
        // One entitlement lookup per request, not per item: the user is the same for all 40 products.
        Entitlement entitlement = entitlements.find(request.userId())
                .orElseGet(() -> Entitlement.initial(request.userId(), now));
        EvaluationContext context = new EvaluationContext(entitlement);

        // Assign and record the exposure BEFORE evaluating (intent to treat, see ExperimentService), then evaluate
        // with the variant's rule overrides applied to the current rules.
        Optional<ExperimentService.Assignment> assignment = experiments.assign(request.userId());
        assignment.ifPresent(a -> experiments.recordExposure(request.userId(), a, now));
        List<DiscountRuleDefinition> rules = assignment
                .map(a -> a.variant().applyTo(catalog.allRules()))
                .orElseGet(catalog::allRules);

        List<EvaluateResponse.ItemResult> results = request.items().stream().map(item -> {
            BigDecimal list = item.listPrice().setScale(2, RoundingMode.UNNECESSARY);
            AppliedDiscount applied = engine.evaluate(context, item.productId(), rules, now);
            metrics.counter("discount.items.evaluated", "rule", applied.ruleId()).increment();
            return new EvaluateResponse.ItemResult(
                    item.productId(), list, applied.percent(),
                    Pricing.finalPrice(list, applied.percent()), applied.ruleId(), applied.reason());
        }).toList();
        EvaluateResponse.ExperimentInfo experiment = assignment
                .map(a -> new EvaluateResponse.ExperimentInfo(a.experimentId(), a.variant().name()))
                .orElse(null);
        return new EvaluateResponse(request.userId(), results, experiment);
    }
}
