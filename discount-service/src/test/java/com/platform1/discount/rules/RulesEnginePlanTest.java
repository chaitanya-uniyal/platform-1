package com.platform1.discount.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.RepeatTier;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Differential test for Phase 8 fix 2: {@code plan(rules, now).evaluate(...)} must pick exactly what the previous
 * per-item stream implementation picked (kept below as {@link #reference}), on random rule sets with ties, inactive and
 * disabled rules, capped percents, every tier and first-order state, and products in and out of campaigns.
 */
class RulesEnginePlanTest {

    private static final Instant NOW = Instant.parse("2026-11-26T12:00:00Z");
    private static final BigDecimal MAX = new BigDecimal("50");
    private final List<DiscountRule> strategies = List.of(new RepeatTierRule(), new FirstOrderRule(),
            new CampaignOverrideRule());
    private final RulesEngine engine = new RulesEngine(strategies, new DiscountProperties(MAX));

    /** The implementation before Phase 8 (commit 01bfebb), verbatim apart from returning a comparable string. */
    private String reference(EvaluationContext context, String productId, List<DiscountRuleDefinition> rules) {
        List<DiscountRule> sorted = strategies.stream().sorted(Comparator.comparing(DiscountRule::type)).toList();
        for (DiscountRule strategy : sorted) {
            Optional<String> hit = rules.stream()
                    .filter(r -> r.type() == strategy.type() && r.isActiveAt(NOW))
                    .sorted(RulesEngine.WITHIN_TYPE)   // the old code plus the audit's tie-break by rule_id
                    .map(r -> strategy.match(context, productId, r).map(m -> {
                        BigDecimal percent = m.percent().min(MAX).setScale(2, RoundingMode.HALF_UP);
                        String reason = percent.compareTo(m.percent()) < 0 ? m.reason() + " (capped)" : m.reason();
                        return r.ruleId() + "|" + percent.toPlainString() + "|" + reason;
                    }))
                    .flatMap(Optional::stream)
                    .findFirst();
            if (hit.isPresent()) {
                return hit.get();
            }
        }
        AppliedDiscount none = AppliedDiscount.none();
        return none.ruleId() + "|" + none.percent().toPlainString() + "|" + none.reason();
    }

    private static String describe(AppliedDiscount d) {
        return d.ruleId() + "|" + d.percent().toPlainString() + "|" + d.reason();
    }

    private static DiscountRuleDefinition randomRule(Random rnd, int n) {
        RuleType type = RuleType.values()[rnd.nextInt(RuleType.values().length)];
        Map<String, Object> params = switch (type) {
            case CAMPAIGN_OVERRIDE -> Map.of("percent", 5 + rnd.nextInt(60),
                    "productIds", List.of("p" + rnd.nextInt(4), "p" + rnd.nextInt(4)));
            case FIRST_ORDER -> Map.of("percent", 5 + rnd.nextInt(60));
            case REPEAT_TIER -> Map.of("BRONZE", rnd.nextInt(20), "SILVER", rnd.nextInt(30), "GOLD", rnd.nextInt(70));
        };
        Instant from = rnd.nextInt(4) == 0 ? NOW.plus(Duration.ofHours(1)) : rnd.nextBoolean() ? null : NOW.minusSeconds(60);
        Instant to = rnd.nextInt(4) == 0 ? NOW : rnd.nextBoolean() ? null : NOW.plus(Duration.ofDays(1));
        if (from != null && to != null && !to.isAfter(from)) {
            to = from.plusSeconds(1);
        }
        return new DiscountRuleDefinition("r" + n, type, params, rnd.nextInt(3), from, to, rnd.nextInt(6) != 0);
    }

    @Test
    void aPlanPicksWhatThePerItemImplementationPicked() {
        Random rnd = new Random(20261126L);
        int compared = 0;
        for (int set = 0; set < 2_000; set++) {
            List<DiscountRuleDefinition> rules = new ArrayList<>();
            int size = rnd.nextInt(8);
            for (int i = 0; i < size; i++) {
                rules.add(randomRule(rnd, i));
            }
            RulesEngine.Plan plan = engine.plan(rules, NOW);
            for (RepeatTier tier : RepeatTier.values()) {
                for (boolean firstOrder : new boolean[] {true, false}) {
                    EvaluationContext ctx = new EvaluationContext(new Entitlement("u", firstOrder, tier, 1, NOW));
                    for (String product : new String[] {"p0", "p1", "p2", "p3", "other"}) {
                        assertThat(describe(plan.evaluate(ctx, product)))
                                .as("rules %s tier %s first %s product %s", rules, tier, firstOrder, product)
                                .isEqualTo(reference(ctx, product, rules));
                        compared++;
                    }
                }
            }
        }
        assertThat(compared).isEqualTo(2_000 * RepeatTier.values().length * 2 * 5);
    }
}
