package com.platform1.discount.rules;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Externalized so the ceiling can differ per environment without a code change. */
@ConfigurationProperties(prefix = "discount")
public record DiscountProperties(BigDecimal maxPercent) {
    public DiscountProperties {
        if (maxPercent == null) {
            maxPercent = new BigDecimal("50");
        }
        if (maxPercent.signum() < 0 || maxPercent.compareTo(new BigDecimal("100")) > 0) {
            throw new IllegalArgumentException("discount.max-percent must be within [0, 100]");
        }
    }
}
