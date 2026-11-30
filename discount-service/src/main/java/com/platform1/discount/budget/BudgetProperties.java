package com.platform1.discount.budget;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code budget.*}.
 *
 * @param ledger             "sql" (Option A, default) or "redis" (Option B); switchable per environment
 * @param redemptionTimeout  the redemption transaction's timeout (every statement in it is bounded by what is left)
 * @param inflightTtl        how long a Redis reservation counts as in flight: a reload subtracts it unless it committed.
 *                           Must be well above {@code redemptionTimeout}, or a slow transaction could commit after its
 *                           entry expired, and a reload in that gap would forget it (overspend)
 */
@ConfigurationProperties(prefix = "budget")
public record BudgetProperties(String ledger, Duration redemptionTimeout, Duration inflightTtl) {
    public BudgetProperties {
        ledger = ledger == null || ledger.isBlank() ? "sql" : ledger;
        redemptionTimeout = redemptionTimeout == null ? Duration.ofSeconds(5) : redemptionTimeout;
        inflightTtl = inflightTtl == null ? Duration.ofSeconds(60) : inflightTtl;
        if (inflightTtl.compareTo(redemptionTimeout.multipliedBy(2)) < 0) {
            throw new IllegalArgumentException("budget.inflight-ttl (" + inflightTtl + ") must be at least twice "
                    + "budget.redemption-timeout (" + redemptionTimeout + ")");
        }
    }
}
