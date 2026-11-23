package com.platform1.discount.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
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
        @NotEmpty @Size(max = EvaluateRequest.MAX_ITEMS) List<@NotNull @Valid Item> items) {

    public static final int MAX_ITEMS = 50;

    public record Item(
            @NotBlank @Pattern(regexp = Ids.PATTERN, message = Ids.MESSAGE) String productId,
            @NotNull @DecimalMin("0.00") @Digits(integer = 7, fraction = 2) BigDecimal listPrice) {}
}
