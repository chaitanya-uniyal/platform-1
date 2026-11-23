package com.platform1.discount.rules;

import java.util.List;

/** Source of rule definitions. Phase 3 swaps the in-code defaults for the database plus a JVM cache. */
public interface RuleCatalog {
    List<DiscountRuleDefinition> allRules();
}
