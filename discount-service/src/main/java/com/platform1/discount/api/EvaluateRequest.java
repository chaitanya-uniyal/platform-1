package com.platform1.discount.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;

/**
 * Limits are part of the contract: unbounded lists are a denial-of-service vector and one slow
 * giant request would blow the latency budget for everyone.
 */
public record EvaluateRequest(
        @NotBlank @Pattern(regexp = Ids.PATTERN, message = Ids.MESSAGE) String userId,
        @NotEmpty @Size(max = EvaluateRequest.MAX_ITEMS) @ValidItems List<Item> items) {

    public static final int MAX_ITEMS = 50;

    /**
     * One product on the page. Its rules are checked by {@link ItemsValidator} (via {@link ValidItems} on the list),
     * not by field annotations: a non-null item, {@code productId} not blank and matching {@link Ids#PATTERN},
     * {@code listPrice} not null, >= 0.00 and at most 7 integer and 2 fraction digits.
     */
    public record Item(String productId, BigDecimal listPrice) {}
}
