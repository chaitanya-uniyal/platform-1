package com.platform1.discount.rules;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

/**
 * Reads values from the JSON-ish params map. Rule params come from data, so they can be malformed;
 * a bad rule must fail loudly rather than silently discount by a wrong amount.
 */
final class RuleParams {

    private RuleParams() {}

    static Optional<BigDecimal> decimal(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) {
            return Optional.empty();
        }
        try {
            BigDecimal d = new BigDecimal(v.toString());
            if (d.signum() < 0 || d.compareTo(new BigDecimal("100")) > 0) {
                throw new IllegalStateException("param '" + key + "' out of range [0,100]: " + d);
            }
            return Optional.of(d);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("param '" + key + "' is not a number: " + v, e);
        }
    }

    static void requireDecimal(DiscountRuleDefinition def, String key) {
        if (decimal(def.params(), key).isEmpty()) {
            throw new IllegalStateException("rule " + def.ruleId() + ": param '" + key + "' is required");
        }
    }

    static void allowOnly(DiscountRuleDefinition def, String... keys) {
        var allowed = java.util.Set.of(keys);
        def.params().keySet().stream().filter(k -> !allowed.contains(k)).findFirst().ifPresent(k -> {
            throw new IllegalStateException("rule " + def.ruleId() + ": unknown param '" + k + "', allowed " + allowed);
        });
    }
}
