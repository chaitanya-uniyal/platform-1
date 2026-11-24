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
     * Fails with {@link IllegalStateException} if the params could fail or be silently ignored at evaluation time.
     * Used when experiment overrides are loaded (Phase 6), so a typo is refused before any user sees it.
     */
    void validate(DiscountRuleDefinition definition);
}
