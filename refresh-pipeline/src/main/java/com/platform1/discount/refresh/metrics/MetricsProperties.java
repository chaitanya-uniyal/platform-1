package com.platform1.discount.refresh.metrics;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code refresh.metrics.*} (defaults in application.yml): how the work command reports while it runs and when it ends.
 *
 * @param address       the interface the live endpoint binds: 127.0.0.1 locally, 0.0.0.0 in a container
 * @param port          the live {@code /metrics} port: 9466 (migration-toolkit holds 9464 and 9465); a second work
 *                      process on the same host needs another (Prometheus scrapes 9466 and 9467); 0 picks a free port
 *                      (tests); a negative value turns it off
 * @param sampleEvery   how often the cycle's shard counts are read from refresh.shards for the live gauges
 * @param pushgateway   base URL of a Prometheus Pushgateway that receives the cycle's outcome when a work process
 *                      ends (it outlives the process, so an alert on FAILED shards keeps firing after the exit); blank =
 *                      no push
 * @param cycleInterval how often a cycle is meant to start (the scheduler's period); pushed with the outcome so an
 *                      alert can compare the last cycle's duration with it (the plan's symptom: the runtime creeps
 *                      toward the length of the cycle)
 */
@ConfigurationProperties("refresh.metrics")
public record MetricsProperties(String address, int port, Duration sampleEvery, String pushgateway,
                                Duration cycleInterval) {

    public MetricsProperties {
        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("refresh.metrics.address must not be blank");
        }
        if (port > 65_535) {
            throw new IllegalArgumentException("refresh.metrics.port must be <= 65535, was " + port);
        }
        if (sampleEvery == null || sampleEvery.isNegative() || sampleEvery.isZero()) {
            throw new IllegalArgumentException("refresh.metrics.sample-every must be positive, was " + sampleEvery);
        }
        if (cycleInterval == null || cycleInterval.isNegative() || cycleInterval.isZero()) {
            throw new IllegalArgumentException("refresh.metrics.cycle-interval must be positive, was " + cycleInterval);
        }
        pushgateway = pushgateway == null ? "" : pushgateway.strip();
        if (!pushgateway.isEmpty()) {
            URI uri = URI.create(pushgateway);
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null) {
                throw new IllegalArgumentException("refresh.metrics.pushgateway must be an http(s) URL, was " + pushgateway);
            }
        }
    }

    public boolean endpointEnabled() {
        return port >= 0;
    }

    public boolean pushEnabled() {
        return !pushgateway.isEmpty();
    }
}
