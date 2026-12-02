package com.platform1.discount.cache;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code cache.dragonfly.*}: the second cache tier (Initiative 2, Phase 7). An empty host means no Dragonfly: every
 * read and write stays on Redis whatever the switches say. Timeouts as for Redis ({@code spring.data.redis}): a slow
 * cache must not become a slow service.
 */
@ConfigurationProperties("cache.dragonfly")
public record DragonflyProperties(String host, Integer port, Duration timeout, Duration connectTimeout) {

    public DragonflyProperties {
        host = host == null ? "" : host.trim();
        port = port == null ? 6379 : port;
        timeout = timeout == null ? Duration.ofMillis(100) : timeout;
        connectTimeout = connectTimeout == null ? Duration.ofMillis(200) : connectTimeout;
    }

    public boolean enabled() {
        return !host.isEmpty();
    }
}
