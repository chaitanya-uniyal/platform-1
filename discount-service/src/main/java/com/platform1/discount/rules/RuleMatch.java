package com.platform1.discount.rules;

import java.math.BigDecimal;

public record RuleMatch(BigDecimal percent, String reason) {}
