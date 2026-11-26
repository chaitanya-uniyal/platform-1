package com.platform1.discount.api;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementReader;
import com.platform1.discount.experiment.ExperimentService;
import com.platform1.discount.legacy.LegacyEntitlementReader;
import com.platform1.discount.rollout.ReadPathRouter;
import com.platform1.discount.rollout.ReadPathRouter.Route;
import com.platform1.discount.rollout.ShadowComparator;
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

/**
 * Evaluate one page of products for one user.
 *
 * <p>The two read paths differ ONLY in where the entitlement comes from: precomputed (cache, then PostgreSQL) or
 * legacy (ask the order service). Rules, the experiment variant and pricing are shared, so the shadow compares the
 * entitlements themselves (the question being migrated) and, as an invariant check, the priced pages.
 */
@Service
public class EvaluationService {

    private final EntitlementReader precomputed;
    private final LegacyEntitlementReader legacy;
    private final ReadPathRouter router;
    private final ShadowComparator shadow;
    private final RuleCatalog catalog;
    private final RulesEngine engine;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final ExperimentService experiments;
    private final Timer precomputedLatency;
    private final Timer legacyLatency;

    public EvaluationService(EntitlementReader precomputed, LegacyEntitlementReader legacy, ReadPathRouter router,
                             ShadowComparator shadow, RuleCatalog catalog, RulesEngine engine,
                             ExperimentService experiments, MeterRegistry metrics, Clock clock) {
        this.precomputed = precomputed;
        this.legacy = legacy;
        this.router = router;
        this.shadow = shadow;
        this.catalog = catalog;
        this.engine = engine;
        this.experiments = experiments;
        this.metrics = metrics;
        this.clock = clock;
        // Percentile histograms so Prometheus can compute p95/p99 per path across instances (Phase 8).
        this.precomputedLatency = timer(metrics, "precomputed");
        this.legacyLatency = timer(metrics, "legacy");
    }

    private static Timer timer(MeterRegistry metrics, String path) {
        return Timer.builder("discount.evaluate").tag("path", path).publishPercentileHistogram().register(metrics);
    }

    public EvaluateResponse evaluate(EvaluateRequest request) {
        Route route = router.route(request.userId());
        Timer latency = route == Route.PRECOMPUTED ? precomputedLatency : legacyLatency;
        return latency.record(() -> doEvaluate(request, route));
    }

    private EvaluateResponse doEvaluate(EvaluateRequest request, Route route) {
        Instant now = clock.instant();
        String userId = request.userId();
        // One entitlement lookup per request, not per item: the user is the same for all 40 products.
        LegacyEntitlementReader.Answer legacyAnswer = route == Route.PRECOMPUTED ? null : legacy.read(userId);
        Entitlement entitlement = legacyAnswer != null ? legacyAnswer.served()
                : precomputed.find(userId).orElseGet(() -> Entitlement.initial(userId, now));

        // Assign and record the exposure BEFORE evaluating (intent to treat, see ExperimentService), then evaluate
        // with the variant's rule overrides applied to the current rules.
        Optional<ExperimentService.Assignment> assignment = experiments.assign(userId);
        assignment.ifPresent(a -> experiments.recordExposure(userId, a, now));
        List<DiscountRuleDefinition> rules = assignment
                .map(a -> a.variant().applyTo(catalog.allRules()))
                .orElseGet(catalog::allRules);

        List<EvaluateResponse.ItemResult> results = price(entitlement, request, rules, now);
        results.forEach(r -> metrics.counter("discount.items.evaluated", "rule", r.rule()).increment());
        if (route == Route.LEGACY_WITH_SHADOW) {
            // Same request, same rules, same instant: only the entitlement source differs.
            shadow.submit(userId, entitlement, legacyAnswer.current(), results,
                    () -> precomputed.find(userId).orElseGet(() -> Entitlement.initial(userId, now)),
                    shadowEntitlement -> price(shadowEntitlement, request, rules, now));
        }
        EvaluateResponse.ExperimentInfo experiment = assignment
                .map(a -> new EvaluateResponse.ExperimentInfo(a.experimentId(), a.variant().name()))
                .orElse(null);
        return new EvaluateResponse(userId, results, experiment);
    }

    /** Pure: no I/O and no metrics, so the shadow path can call it without side effects. */
    private List<EvaluateResponse.ItemResult> price(Entitlement entitlement, EvaluateRequest request,
                                                    List<DiscountRuleDefinition> rules, Instant now) {
        EvaluationContext context = new EvaluationContext(entitlement);
        RulesEngine.Plan plan = engine.plan(rules, now);   // once per request, not per item
        return request.items().stream().map(item -> {
            BigDecimal list = item.listPrice().setScale(2, RoundingMode.UNNECESSARY);
            AppliedDiscount applied = plan.evaluate(context, item.productId());
            return new EvaluateResponse.ItemResult(item.productId(), list, applied.percent(),
                    Pricing.finalPrice(list, applied.percent()), applied.ruleId(), applied.reason());
        }).toList();
    }
}
