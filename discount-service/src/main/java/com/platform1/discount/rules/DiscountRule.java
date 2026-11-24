package com.platform1.discount.rules;

import java.util.Optional;

/**
 * Strategy pattern: one implementation per {@link RuleType}. Adding a rule type means adding a class
 * and an enum constant, without touching the engine (open/closed).
 */
public interface DiscountRule {

    RuleType type();

    Optional<RuleMatch> match(EvaluationContext context, String productId, DiscountRuleDefinition definition);

    /**
     * Fails with {@link IllegalStateException} if a param this rule reads has a value that would fail at evaluation
     * time (missing required value, not a number, out of range, wrong type). Keys the rule does not read are ignored
     * here, exactly as {@link #match} ignores them. Used when experiment overrides are loaded (Phase 6).
     */
    void validate(DiscountRuleDefinition definition);

    /** The param keys this rule reads. An experiment override with any other key is a typo and is refused. */
    java.util.Set<String> paramNames();
}
