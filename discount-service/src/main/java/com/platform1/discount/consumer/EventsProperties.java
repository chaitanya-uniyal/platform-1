package com.platform1.discount.consumer;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "events.orders-placed")
public record EventsProperties(String topic, int partitions, int maxAttempts, long retryDelayMs) {
    public EventsProperties {
        topic = topic == null ? "orders.placed" : topic;
        partitions = partitions <= 0 ? 3 : partitions;
        maxAttempts = maxAttempts <= 0 ? 4 : maxAttempts;
        retryDelayMs = retryDelayMs <= 0 ? 5000 : retryDelayMs;
    }
}
