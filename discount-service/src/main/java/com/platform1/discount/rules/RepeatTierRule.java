package com.platform1.discount.rules;

import com.platform1.discount.entitlement.RepeatTier;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** params: a percentage per tier name, e.g. {"BRONZE": 5, "SILVER": 10, "GOLD": 15}. */
@Component
public class RepeatTierRule implements DiscountRule {

    @Override
    public RuleType type() {
        return RuleType.REPEAT_TIER;
    }

    @Override
    public Optional<RuleMatch> match(EvaluationContext context, String productId, DiscountRuleDefinition def) {
        RepeatTier tier = context.entitlement().repeatTier();
        if (tier == RepeatTier.NONE) {
            return Optional.empty();
        }
        return RuleParams.decimal(def.params(), tier.name()).map(p -> new RuleMatch(p, "repeat tier " + tier));
    }

    /** Unknown keys are refused: a typo such as "GLOD" would otherwise silently give GOLD buyers nothing. */
    @Override
    public void validate(DiscountRuleDefinition def) {
        String[] tiers = java.util.Arrays.stream(RepeatTier.values()).filter(t -> t != RepeatTier.NONE)
                .map(Enum::name).toArray(String[]::new);
        RuleParams.allowOnly(def, tiers);
        for (String t : tiers) {
            RuleParams.decimal(def.params(), t);
        }
    }
}
