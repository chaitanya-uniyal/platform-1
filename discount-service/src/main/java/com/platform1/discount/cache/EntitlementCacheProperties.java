package com.platform1.discount.cache;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "cache.entitlement")
public record EntitlementCacheProperties(Duration ttl, Duration negativeTtl, double jitter) {

    public EntitlementCacheProperties {
        ttl = ttl == null ? Duration.ofMinutes(10) : ttl;
        negativeTtl = negativeTtl == null ? Duration.ofSeconds(30) : negativeTtl;
        if (ttl.isZero() || ttl.isNegative() || negativeTtl.isZero() || negativeTtl.isNegative()) {
            throw new IllegalArgumentException("cache TTLs must be positive");
        }
        if (jitter < 0 || jitter >= 1) {
            throw new IllegalArgumentException("cache jitter must be in [0, 1)");
        }
    }
}
