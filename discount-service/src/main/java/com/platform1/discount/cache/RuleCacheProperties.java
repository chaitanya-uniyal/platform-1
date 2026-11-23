package com.platform1.discount.cache;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "cache.rules")
public record RuleCacheProperties(Duration refreshAfter) {
    public RuleCacheProperties {
        refreshAfter = refreshAfter == null ? Duration.ofSeconds(30) : refreshAfter;
        if (refreshAfter.isZero() || refreshAfter.isNegative()) {
            throw new IllegalArgumentException("cache.rules.refresh-after must be positive");
        }
    }
}
