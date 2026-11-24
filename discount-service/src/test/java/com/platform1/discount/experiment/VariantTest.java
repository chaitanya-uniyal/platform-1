package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.rules.DiscountRuleDefinition;
import com.platform1.discount.rules.RuleType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VariantTest {

    private final DiscountRuleDefinition campaign = new DiscountRuleDefinition("campaign-demo",
            RuleType.CAMPAIGN_OVERRIDE, Map.of("percent", 30, "productIds", List.of("promo-sku-1")), 10, null, null, true);
    private final DiscountRuleDefinition first = new DiscountRuleDefinition("first-order-default",
            RuleType.FIRST_ORDER, Map.of("percent", 20), 10, null, null, true);
    private final List<DiscountRuleDefinition> rules = List.of(campaign, first);

    @Test
    void controlReturnsTheSameListInstance() {
        assertThat(Variant.control("control", 50).applyTo(rules)).isSameAs(rules);
    }

    @Test
    void overrideKeysWinAndOtherParamsAreKept() {
        Variant v = new Variant("t", 50, Map.of("campaign-demo", Map.of("percent", 35)));
        DiscountRuleDefinition changed = v.applyTo(rules).get(0);
        assertThat(changed.params()).containsEntry("percent", 35).containsEntry("productIds", List.of("promo-sku-1"));
        assertThat(changed.priority()).isEqualTo(10);
        assertThat(v.applyTo(rules).get(1)).isSameAs(first);   // not overridden: untouched
    }

    @Test
    void doesNotMutateTheSharedRules() {
        new Variant("t", 50, Map.of("first-order-default", Map.of("percent", 25))).applyTo(rules);
        assertThat(first.params()).containsEntry("percent", 20);
    }
}
