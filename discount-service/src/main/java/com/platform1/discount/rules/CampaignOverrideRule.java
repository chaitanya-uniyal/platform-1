package com.platform1.discount.rules;

import java.util.Collection;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Highest precedence: a campaign can force a percentage, optionally only for listed products. */
@Component
public class CampaignOverrideRule implements DiscountRule {

    @Override
    public RuleType type() {
        return RuleType.CAMPAIGN_OVERRIDE;
    }

    @Override
    public Optional<RuleMatch> match(EvaluationContext context, String productId, DiscountRuleDefinition def) {
        Object products = def.params().get("productIds");
        if (products instanceof Collection<?> ids && !ids.contains(productId)) {
            return Optional.empty();
        }
        return RuleParams.decimal(def.params(), "percent")
                .map(p -> new RuleMatch(p, "campaign override " + def.ruleId()));
    }

    @Override
    public java.util.Set<String> paramNames() {
        return java.util.Set.of("percent", "productIds");
    }

    @Override
    public void validate(DiscountRuleDefinition def) {
        RuleParams.requireDecimal(def, "percent");
        Object products = def.params().get("productIds");
        if (products != null && !(products instanceof Collection<?> ids && ids.stream().allMatch(String.class::isInstance))) {
            throw new IllegalStateException("rule " + def.ruleId() + ": 'productIds' must be a list of strings");
        }
    }
}
