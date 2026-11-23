package com.platform1.discount.rules;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * All money math in one place. BigDecimal only: binary floating point cannot represent 0.10 exactly,
 * and errors accumulate across 40 items. The discount AMOUNT is rounded to cents (HALF_UP, the
 * convention customers expect) and subtracted, so list - discount = final always holds exactly.
 */
public final class Pricing {

    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private Pricing() {}

    public static BigDecimal finalPrice(BigDecimal listPrice, BigDecimal percent) {
        BigDecimal discount = listPrice.multiply(percent).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        return listPrice.subtract(discount).setScale(2, RoundingMode.UNNECESSARY);
    }
}
