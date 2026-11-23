package com.platform1.discount.rules;

import com.platform1.discount.entitlement.Entitlement;

/** What a rule may look at for one request. */
public record EvaluationContext(Entitlement entitlement) {}
