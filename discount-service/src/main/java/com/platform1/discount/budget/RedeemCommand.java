package com.platform1.discount.budget;

import java.math.BigDecimal;

public record RedeemCommand(String idempotencyKey, String userId, String campaignId, BigDecimal amount) {}
