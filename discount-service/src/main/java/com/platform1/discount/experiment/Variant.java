package com.platform1.discount.experiment;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One arm of an experiment.
 *
 * @param name      shown in the evaluate response and stored in {@code exposure_log.variant}
 * @param weight    share of the experiment's traffic, in percent; the weights of an experiment sum to 100
 * @param overrides rule ID to rule params; those params are merged over the rule's own params for users in this
 *                  variant (for example {@code {"first-order-default": {"percent": 25}}}). Empty = control.
 */
public record Variant(String name, int weight, Map<String, Map<String, Object>> overrides) {

    public Variant {
        if (name == null || !name.matches(Experiment.ID_PATTERN)) {
            throw new IllegalArgumentException("variant name must match " + Experiment.ID_PATTERN + ": " + name);
        }
        if (weight < 1 || weight > 100) {
            throw new IllegalArgumentException("variant " + name + " weight must be 1-100: " + weight);
        }
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        (overrides == null ? Map.<String, Map<String, Object>>of() : overrides).forEach((ruleId, params) -> {
            Objects.requireNonNull(ruleId, "override rule id");
            if (params == null || params.isEmpty()) {
                throw new IllegalArgumentException("variant " + name + " override for " + ruleId + " has no params");
            }
            copy.put(ruleId, Map.copyOf(params));
        });
        overrides = Map.copyOf(copy);
    }

    public static Variant control(String name, int weight) {
        return new Variant(name, weight, Map.of());
    }
}
