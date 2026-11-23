package com.platform1.discount.rules;

import java.math.BigDecimal;

/** Outcome for one item. {@code ruleId} is "NONE" when nothing applied. */
public record AppliedDiscount(BigDecimal percent, String ruleId, RuleType ruleType, String reason) {

    public static final String NO_RULE = "NONE";

    public static AppliedDiscount none() {
        return new AppliedDiscount(BigDecimal.ZERO.setScale(2), NO_RULE, null, "no discount applies");
    }
}
