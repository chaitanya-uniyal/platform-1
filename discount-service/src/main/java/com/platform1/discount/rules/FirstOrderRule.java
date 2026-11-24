package com.platform1.discount.rules;

import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class FirstOrderRule implements DiscountRule {

    @Override
    public RuleType type() {
        return RuleType.FIRST_ORDER;
    }

    @Override
    public Optional<RuleMatch> match(EvaluationContext context, String productId, DiscountRuleDefinition def) {
        if (!context.entitlement().firstOrderEligible()) {
            return Optional.empty();
        }
        return RuleParams.decimal(def.params(), "percent").map(p -> new RuleMatch(p, "first order"));
    }

    @Override
    public java.util.Set<String> paramNames() {
        return java.util.Set.of("percent");
    }

    @Override
    public void validate(DiscountRuleDefinition def) {
        RuleParams.requireDecimal(def, "percent");
    }
}
