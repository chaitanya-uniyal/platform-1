package com.platform1.discount.rules;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Picks the winning rule per item: the first rule TYPE (in {@link RuleType} order) that has an
 * active, matching definition wins; within a type the highest priority wins. Winner takes all (no
 * stacking), and the result is clamped to the configured maximum so a bad rule can never give away
 * more than the ceiling.
 */
@Component
public class RulesEngine {

    private final List<DiscountRule> strategies;
    private final BigDecimal maxPercent;

    public RulesEngine(List<DiscountRule> strategies, DiscountProperties properties) {
        this.strategies = strategies.stream().sorted(Comparator.comparing(DiscountRule::type)).toList();
        this.maxPercent = properties.maxPercent();
    }

    /** One item, one-off. For many items with the same rules and instant, build a {@link #plan} once instead. */
    public AppliedDiscount evaluate(
            EvaluationContext context, String productId, List<DiscountRuleDefinition> rules, Instant now) {
        return plan(rules, now).evaluate(context, productId);
    }

    /**
     * Within one rule type: the highest priority wins, and a tie goes to the smallest {@code rule_id}. Until the
     * Initiative 1 audit a tie kept the catalog's order, which is whatever order PostgreSQL returned the rows in (the
     * query has no ORDER BY), so two equal rules could swap winners between restarts: not the plan's "fixed precedence".
     */
    static final Comparator<DiscountRuleDefinition> WITHIN_TYPE =
            Comparator.comparingInt(DiscountRuleDefinition::priority).reversed()
                    .thenComparing(DiscountRuleDefinition::ruleId);

    /**
     * The rules active at {@code now}, grouped by strategy in precedence order and sorted {@link #WITHIN_TYPE}. A request prices its 40
     * items against the same rules at the same instant, so this filtering and sorting is done once per request, not
     * once per item and type (Phase 8: it was 13% of the CPU of a 40-item request).
     */
    public Plan plan(List<DiscountRuleDefinition> rules, Instant now) {
        List<List<DiscountRuleDefinition>> byStrategy = new ArrayList<>(strategies.size());
        for (DiscountRule strategy : strategies) {
            List<DiscountRuleDefinition> active = new ArrayList<>();
            for (DiscountRuleDefinition r : rules) {
                if (r.type() == strategy.type() && r.isActiveAt(now)) {
                    active.add(r);
                }
            }
            active.sort(WITHIN_TYPE);
            byStrategy.add(List.copyOf(active));
        }
        return new Plan(byStrategy);
    }

    /** Rules prepared for one request; immutable, so it can be shared by the shadow comparison too. */
    public final class Plan {
        private final List<List<DiscountRuleDefinition>> byStrategy;

        private Plan(List<List<DiscountRuleDefinition>> byStrategy) {
            this.byStrategy = byStrategy;
        }

        /** The first type (in precedence order) with a matching rule wins; within it the highest priority. */
        public AppliedDiscount evaluate(EvaluationContext context, String productId) {
            for (int i = 0; i < strategies.size(); i++) {
                DiscountRule strategy = strategies.get(i);
                for (DiscountRuleDefinition r : byStrategy.get(i)) {
                    Optional<RuleMatch> match = strategy.match(context, productId, r);
                    if (match.isPresent()) {
                        return applied(r, match.get());
                    }
                }
            }
            return AppliedDiscount.none();
        }
    }

    /** @throws IllegalStateException if a param the rule reads has an invalid value */
    public void validate(DiscountRuleDefinition rule) {
        strategy(rule.type()).validate(rule);
    }

    /** The param keys a rule of this type reads. */
    public java.util.Set<String> paramNames(RuleType type) {
        return strategy(type).paramNames();
    }

    private DiscountRule strategy(RuleType type) {
        return strategies.stream().filter(s -> s.type() == type).findFirst()
                .orElseThrow(() -> new IllegalStateException("no strategy for rule type " + type));
    }

    private AppliedDiscount applied(DiscountRuleDefinition rule, RuleMatch match) {
        BigDecimal percent = match.percent().min(maxPercent).setScale(2, RoundingMode.HALF_UP);
        String reason = percent.compareTo(match.percent()) < 0 ? match.reason() + " (capped)" : match.reason();
        return new AppliedDiscount(percent, rule.ruleId(), rule.type(), reason);
    }
}
