package com.platform1.discount.api;

import com.platform1.discount.budget.Redemption;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record RedemptionResponse(UUID redemptionId, String idempotencyKey, String userId, String campaignId,
                                 BigDecimal amount, Instant createdAt) {

    static RedemptionResponse of(Redemption r) {
        return new RedemptionResponse(r.redemptionId(), r.idempotencyKey(), r.userId(), r.campaignId(),
                r.amount(), r.createdAt());
    }
}
