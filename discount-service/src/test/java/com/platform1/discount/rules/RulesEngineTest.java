package com.platform1.discount.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.RepeatTier;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RulesEngineTest {

    private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

    private final RulesEngine engine = new RulesEngine(
            List.of(new RepeatTierRule(), new FirstOrderRule(), new CampaignOverrideRule()), // deliberately unsorted
            new DiscountProperties(new BigDecimal("50")));

    private static DiscountRuleDefinition rule(String id, RuleType type, Map<String, Object> params, int priority) {
        return new DiscountRuleDefinition(id, type, params, priority, null, null, true);
    }

    private static EvaluationContext ctx(boolean firstOrder, RepeatTier tier) {
        return new EvaluationContext(new Entitlement("u1", firstOrder, tier, 1, NOW));
    }

    private final DiscountRuleDefinition campaign = rule("camp", RuleType.CAMPAIGN_OVERRIDE,
            Map.of("percent", 30, "productIds", List.of("p1")), 1);
    private final DiscountRuleDefinition first = rule("first", RuleType.FIRST_ORDER, Map.of("percent", 20), 1);
    private final DiscountRuleDefinition tier = rule("tier", RuleType.REPEAT_TIER,
            Map.of("BRONZE", 5, "SILVER", 10, "GOLD", 15), 1);
    private final List<DiscountRuleDefinition> all = List.of(tier, first, campaign);

    @Test
    void campaignOverrideBeatsFirstOrder() {
        AppliedDiscount d = engine.evaluate(ctx(true, RepeatTier.NONE), "p1", all, NOW);
        assertThat(d.ruleId()).isEqualTo("camp");
        assertThat(d.percent()).isEqualByComparingTo("30");
    }

    @Test
    void campaignOnlyAppliesToListedProducts() {
        AppliedDiscount d = engine.evaluate(ctx(true, RepeatTier.NONE), "other", all, NOW);
        assertThat(d.ruleId()).isEqualTo("first");
    }

    @Test
    void firstOrderBeatsRepeatTier() {
        // Inconsistent state on purpose: both apply, precedence decides.
        AppliedDiscount d = engine.evaluate(ctx(true, RepeatTier.GOLD), "x", all, NOW);
        assertThat(d.ruleType()).isEqualTo(RuleType.FIRST_ORDER);
    }

    @Test
    void repeatTierAppliesForReturningBuyer() {
        AppliedDiscount d = engine.evaluate(ctx(false, RepeatTier.SILVER), "x", all, NOW);
        assertThat(d.ruleType()).isEqualTo(RuleType.REPEAT_TIER);
        assertThat(d.percent()).isEqualByComparingTo("10");
    }

    @Test
    void noRuleAppliesWhenNothingMatches() {
        AppliedDiscount d = engine.evaluate(ctx(false, RepeatTier.NONE), "x", all, NOW);
        assertThat(d.ruleId()).isEqualTo(AppliedDiscount.NO_RULE);
        assertThat(d.percent()).isEqualByComparingTo("0");
    }

    @Test
    void discountIsCappedAtConfiguredMaximum() {
        var huge = rule("huge", RuleType.FIRST_ORDER, Map.of("percent", 90), 1);
        AppliedDiscount d = engine.evaluate(ctx(true, RepeatTier.NONE), "x", List.of(huge), NOW);
        assertThat(d.percent()).isEqualByComparingTo("50");
        assertThat(d.reason()).contains("capped");
    }

    @Test
    void higherPriorityWinsWithinTheSameType() {
        var low = rule("low", RuleType.FIRST_ORDER, Map.of("percent", 10), 1);
        var high = rule("high", RuleType.FIRST_ORDER, Map.of("percent", 25), 9);
        AppliedDiscount d = engine.evaluate(ctx(true, RepeatTier.NONE), "x", List.of(low, high), NOW);
        assertThat(d.ruleId()).isEqualTo("high");
    }

    @Test
    void aTieOnTypeAndPriorityGoesToTheSmallestRuleIdWhateverTheLoadOrder() {
        var b = rule("b-rule", RuleType.FIRST_ORDER, Map.of("percent", 25), 5);
        var a = rule("a-rule", RuleType.FIRST_ORDER, Map.of("percent", 10), 5);
        var c = rule("c-rule", RuleType.FIRST_ORDER, Map.of("percent", 30), 5);
        for (List<DiscountRuleDefinition> order : List.of(List.of(a, b, c), List.of(c, b, a), List.of(b, c, a))) {
            AppliedDiscount d = engine.evaluate(ctx(true, RepeatTier.NONE), "x", order, NOW);
            assertThat(d.ruleId()).as("load order %s", order.stream().map(DiscountRuleDefinition::ruleId).toList())
                    .isEqualTo("a-rule");
        }
    }

    @Test
    void disabledAndExpiredRulesAreIgnored() {
        var disabled = new DiscountRuleDefinition("d", RuleType.FIRST_ORDER, Map.of("percent", 20), 1, null, null, false);
        var expired = new DiscountRuleDefinition("e", RuleType.FIRST_ORDER, Map.of("percent", 20), 1,
                null, NOW.minusSeconds(1), true);
        var future = new DiscountRuleDefinition("f", RuleType.FIRST_ORDER, Map.of("percent", 20), 1,
                NOW.plusSeconds(1), null, true);
        AppliedDiscount d = engine.evaluate(ctx(true, RepeatTier.NONE), "x", List.of(disabled, expired, future), NOW);
        assertThat(d.ruleId()).isEqualTo(AppliedDiscount.NO_RULE);
    }

    @Test
    void activeWindowIsInclusiveStartExclusiveEnd() {
        var r = new DiscountRuleDefinition("r", RuleType.FIRST_ORDER, Map.of("percent", 20), 1, NOW, NOW.plusSeconds(10), true);
        assertThat(r.isActiveAt(NOW)).isTrue();
        assertThat(r.isActiveAt(NOW.plusSeconds(10))).isFalse();
    }

    @Test
    void malformedRuleParamsFailLoudly() {
        var bad = rule("bad", RuleType.FIRST_ORDER, Map.of("percent", "abc"), 1);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> engine.evaluate(ctx(true, RepeatTier.NONE), "x", List.of(bad), NOW))
                .isInstanceOf(IllegalStateException.class);
    }
}
