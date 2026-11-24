package com.platform1.discount.rules;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RuleValidationTest {

    private final RulesEngine engine = new RulesEngine(
            List.of(new RepeatTierRule(), new FirstOrderRule(), new CampaignOverrideRule()),
            new DiscountProperties(new BigDecimal("50")));

    private static DiscountRuleDefinition rule(RuleType type, Map<String, Object> params) {
        return new DiscountRuleDefinition("r1", type, params, 1, null, null, true);
    }

    @Test
    void theSeededDefaultRulesAreValid() {
        assertThatCode(() -> {
            engine.validate(rule(RuleType.CAMPAIGN_OVERRIDE, Map.of("percent", 30, "productIds", List.of("promo-sku-1"))));
            engine.validate(rule(RuleType.FIRST_ORDER, Map.of("percent", 20)));
            engine.validate(rule(RuleType.REPEAT_TIER, Map.of("BRONZE", 5, "SILVER", 10, "GOLD", 15)));
        }).doesNotThrowAnyException();
    }

    @Test
    void rejectsANonNumericOrOutOfRangePercent() {
        assertThatThrownBy(() -> engine.validate(rule(RuleType.FIRST_ORDER, Map.of("percent", "thirty"))))
                .hasMessageContaining("not a number");
        assertThatThrownBy(() -> engine.validate(rule(RuleType.CAMPAIGN_OVERRIDE, Map.of("percent", 150))))
                .hasMessageContaining("out of range");
    }

    @Test
    void rejectsAMissingRequiredPercent() {
        assertThatThrownBy(() -> engine.validate(rule(RuleType.FIRST_ORDER, Map.of())))
                .hasMessageContaining("required");
    }

    @Test
    void rejectsUnknownKeysSoTyposCannotSilentlyDoNothing() {
        assertThatThrownBy(() -> engine.validate(rule(RuleType.REPEAT_TIER, Map.of("GLOD", 15))))
                .hasMessageContaining("unknown param 'GLOD'");
        assertThatThrownBy(() -> engine.validate(rule(RuleType.FIRST_ORDER, Map.of("percent", 20, "pct", 25))))
                .hasMessageContaining("unknown param 'pct'");
    }

    @Test
    void rejectsProductIdsThatAreNotAListOfStrings() {
        assertThatThrownBy(() -> engine.validate(rule(RuleType.CAMPAIGN_OVERRIDE,
                Map.of("percent", 30, "productIds", "promo-sku-1")))).hasMessageContaining("list of strings");
        assertThatThrownBy(() -> engine.validate(rule(RuleType.CAMPAIGN_OVERRIDE,
                Map.of("percent", 30, "productIds", List.of(1, 2))))).hasMessageContaining("list of strings");
    }
}
