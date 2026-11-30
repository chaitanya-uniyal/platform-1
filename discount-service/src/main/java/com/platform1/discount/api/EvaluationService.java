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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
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
    /** One counter per rule ID, built once. Rule IDs come from the database, so they cannot all be registered up front. */
    private final Map<String, Counter> itemsByRule = new ConcurrentHashMap<>();
    private final Map<String, Timer> guardrails = new ConcurrentHashMap<>();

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
        long started = System.nanoTime();
        Optional<ExperimentService.Assignment> assignment = Optional.empty();
        try {
            assignment = experiments.assign(request.userId());
            EvaluateResponse response = evaluateAssigned(request, route, assignment);
            guardrail(assignment, "ok", started);
            return response;
        } catch (RuntimeException e) {
            guardrail(assignment, "error", started);
            throw e;
        }
    }

    /**
     * {@code experiment.evaluate{experiment,variant,outcome}}: latency and errors per variant (Phase 6 open issue: a
     * variant that is slower or fails more would only have shown up through the SRM check). A guardrail compares arms
     * on these; nothing is recorded for users outside every experiment.
     */
    private void guardrail(Optional<ExperimentService.Assignment> assignment, String outcome, long started) {
        assignment.ifPresent(a -> guardrails.computeIfAbsent(a.experimentId() + '\u0000' + a.variant().name() + '\u0000' + outcome,
                k -> Timer.builder("experiment.evaluate").tag("experiment", a.experimentId()).tag("variant", a.variant().name())
                        .tag("outcome", outcome).publishPercentileHistogram().register(metrics))
                .record(System.nanoTime() - started, java.util.concurrent.TimeUnit.NANOSECONDS));
    }

    private EvaluateResponse evaluateAssigned(EvaluateRequest request, Route route,
                                              Optional<ExperimentService.Assignment> assignment) {
        Instant now = clock.instant();
        String userId = request.userId();
        // One entitlement lookup per request, not per item: the user is the same for all 40 products.
        LegacyEntitlementReader.Answer legacyAnswer = route == Route.PRECOMPUTED ? null : legacy.read(userId);
        Entitlement entitlement = legacyAnswer != null ? legacyAnswer.served()
                : precomputed.find(userId).orElseGet(() -> Entitlement.initial(userId, now));

        // Assign and record the exposure BEFORE evaluating (intent to treat, see ExperimentService), then evaluate
        // with the variant's rule overrides applied to the current rules.
        assignment.ifPresent(a -> experiments.recordExposure(userId, a, now));
        List<DiscountRuleDefinition> rules = assignment
                .map(a -> a.variant().applyTo(catalog.allRules()))
                .orElseGet(catalog::allRules);

        List<EvaluateResponse.ItemResult> results = price(entitlement, request, rules, now);
        countByRule(results);
        if (route == Route.LEGACY_WITH_SHADOW) {
            // Same request, same rules, same instant: only the entitlement source differs.
            shadow.submit(userId, entitlement, legacyAnswer.current(), results,
                    () -> precomputed.peek(userId).orElseGet(() -> Entitlement.initial(userId, now)),   // no cache fill
                    shadowEntitlement -> price(shadowEntitlement, request, rules, now));
        }
        EvaluateResponse.ExperimentInfo experiment = assignment
                .map(a -> new EvaluateResponse.ExperimentInfo(a.experimentId(), a.variant().name()))
                .orElse(null);
        return new EvaluateResponse(userId, results, experiment);
    }

    /**
     * {@code discount.items.evaluated{rule}}: one increment per rule per request (not per item), through a cached
     * counter. The registry lookup it replaces built and sorted a meter ID for each of the 40 items (Phase 8 open issue).
     */
    private void countByRule(List<EvaluateResponse.ItemResult> results) {
        Map<String, Long> perRule = new HashMap<>();
        for (EvaluateResponse.ItemResult r : results) {
            perRule.merge(r.rule(), 1L, Long::sum);
        }
        perRule.forEach((rule, n) -> itemsByRule
                .computeIfAbsent(rule, id -> metrics.counter("discount.items.evaluated", "rule", id)).increment(n));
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
