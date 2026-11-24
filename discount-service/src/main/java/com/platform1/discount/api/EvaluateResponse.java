package com.platform1.discount.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;

public record EvaluateResponse(
        String userId,
        List<ItemResult> items,
        @JsonInclude(JsonInclude.Include.NON_NULL) ExperimentInfo experiment) {

    public record ItemResult(
            String productId,
            BigDecimal listPrice,
            BigDecimal discountPercent,
            BigDecimal finalPrice,
            String rule,
            String reason) {}

    /** Present only when the user is in a running experiment's traffic (Phase 6); omitted from the JSON otherwise. */
    public record ExperimentInfo(String experimentId, String variant) {}
}
