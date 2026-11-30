package com.platform1.discount.migration.metrics;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code toolkit.metrics.*}: where a long-running command serves its Prometheus metrics.
 *
 * @param address the interface to bind: 127.0.0.1 locally (like every port in infra/docker-compose.yml), 0.0.0.0 in a
 *                container that Prometheus scrapes over the network
 * @param port    9464 by default; 0 picks a free port (tests); a negative value turns the endpoint off. A second
 *                command running at the same time needs another port (Prometheus scrapes 9464 and 9465)
 */
@ConfigurationProperties("toolkit.metrics")
public record MetricsProperties(String address, int port) {

    public MetricsProperties {
        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("toolkit.metrics.address must not be blank");
        }
        if (port > 65_535) {
            throw new IllegalArgumentException("toolkit.metrics.port must be <= 65535, was " + port);
        }
    }

    public boolean enabled() {
        return port >= 0;
    }
}
