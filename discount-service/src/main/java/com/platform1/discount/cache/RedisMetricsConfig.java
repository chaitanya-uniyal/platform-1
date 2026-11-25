package com.platform1.discount.cache;

import io.lettuce.core.metrics.MicrometerOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redis command latency as histogram buckets (Phase 8).
 *
 * <p>Spring Boot already records {@code lettuce.command.completion} and {@code lettuce.command.firstresponse}, but by
 * default as client-side percentiles, which cannot be combined across instances or re-aggregated by Prometheus. With
 * buckets, {@code histogram_quantile} gives the Redis p99 next to the request p99, so a slow Redis is visible as such.
 * Boot's auto-configuration backs off when this bean exists.
 */
@Configuration(proxyBeanMethods = false)
class RedisMetricsConfig {

    @Bean
    MicrometerOptions lettuceMicrometerOptions() {
        return MicrometerOptions.builder().histogram(true).build();
    }
}
