package com.platform1.discount.rules;

/** Declaration order IS the precedence: campaign override, then first-order, then repeat tier. */
public enum RuleType {
    CAMPAIGN_OVERRIDE,
    FIRST_ORDER,
    REPEAT_TIER
}
