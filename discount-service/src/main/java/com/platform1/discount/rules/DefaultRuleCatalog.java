package com.platform1.discount.rules;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * TEMPORARY (Phase 2): synthetic defaults so the API is usable before storage exists. Replaced by a
 * database-backed catalog in Phase 3.
 */
@Component
public class DefaultRuleCatalog implements RuleCatalog {

    private static final List<DiscountRuleDefinition> RULES = List.of(
            new DiscountRuleDefinition("campaign-demo", RuleType.CAMPAIGN_OVERRIDE,
                    Map.of("percent", 30, "productIds", List.of("promo-sku-1")), 10, null, null, true),
            new DiscountRuleDefinition("first-order-default", RuleType.FIRST_ORDER,
                    Map.of("percent", 20), 10, null, null, true),
            new DiscountRuleDefinition("repeat-tier-default", RuleType.REPEAT_TIER,
                    Map.of("BRONZE", 5, "SILVER", 10, "GOLD", 15), 10, null, null, true));

    @Override
    public List<DiscountRuleDefinition> allRules() {
        return RULES;
    }
}
