package com.platform1.discount.budget;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** A durable record of a discount spent (the {@code redemptions} row). */
public record Redemption(UUID redemptionId, String idempotencyKey, String userId, String campaignId,
                         BigDecimal amount, Instant createdAt) {

    /** Same logical request? Used to tell a genuine retry from a reused key. */
    boolean sameRequestAs(RedeemCommand cmd) {
        return userId.equals(cmd.userId()) && campaignId.equals(cmd.campaignId()) && amount.compareTo(cmd.amount()) == 0;
    }
}
