package com.platform1.discount.rules;

import java.time.Instant;
import java.util.Map;

/**
 * A rule as data (the {@code discount_rules} row). Product changes parameters without a deploy;
 * the behaviour for each {@link RuleType} lives in a {@link DiscountRule} strategy.
 * {@code priority} only breaks ties between rules of the same type (higher wins).
 */
public record DiscountRuleDefinition(
        String ruleId,
        RuleType type,
        Map<String, Object> params,
        int priority,
        Instant activeFrom,
        Instant activeTo,
        boolean enabled) {

    public DiscountRuleDefinition {
        params = params == null ? Map.of() : Map.copyOf(params);
    }

    public boolean isActiveAt(Instant now) {
        return enabled
                && (activeFrom == null || !now.isBefore(activeFrom))
                && (activeTo == null || now.isBefore(activeTo));
    }
}
