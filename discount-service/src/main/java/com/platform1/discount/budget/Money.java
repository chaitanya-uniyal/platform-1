package com.platform1.discount.budget;

import java.math.BigDecimal;

/** Validation shared by every ledger: amounts are positive and have at most 2 decimal places. */
public final class Money {

    private Money() {}

    public static BigDecimal requirePositiveCents(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("amount must be > 0");
        }
        if (amount.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("amount must have at most 2 decimal places: " + amount);
        }
        return amount.setScale(2);
    }

    /** Redis has no decimal type: we store integer cents, which Lua numbers represent exactly up to 2^53. */
    public static long toCents(BigDecimal amount) {
        return amount.movePointRight(2).longValueExact();
    }
}
