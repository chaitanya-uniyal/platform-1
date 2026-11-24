package com.platform1.discount.rules;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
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

    public AppliedDiscount evaluate(
            EvaluationContext context, String productId, List<DiscountRuleDefinition> rules, Instant now) {
        for (DiscountRule strategy : strategies) {
            Optional<AppliedDiscount> hit = rules.stream()
                    .filter(r -> r.type() == strategy.type() && r.isActiveAt(now))
                    .sorted(Comparator.comparingInt(DiscountRuleDefinition::priority).reversed())
                    .map(r -> strategy.match(context, productId, r).map(m -> applied(r, m)))
                    .flatMap(Optional::stream)
                    .findFirst();
            if (hit.isPresent()) {
                return hit.get();
            }
        }
        return AppliedDiscount.none();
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
