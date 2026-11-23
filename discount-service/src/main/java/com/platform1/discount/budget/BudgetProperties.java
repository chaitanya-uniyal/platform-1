package com.platform1.discount.budget;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Which ledger backs redemptions: "sql" (Option A, default) or "redis" (Option B). Switchable per environment. */
@ConfigurationProperties(prefix = "budget")
public record BudgetProperties(String ledger) {
    public BudgetProperties {
        ledger = ledger == null || ledger.isBlank() ? "sql" : ledger;
    }
}
