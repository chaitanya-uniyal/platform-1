package com.platform1.discount.legacy;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param baseUrl        the order service; if empty, the in-process simulator's URL is used (local and tests)
 * @param connectTimeout fail fast when the order service is unreachable
 * @param readTimeout    upper bound on one call; the legacy path's latency can never exceed roughly this
 * @param simulator      the SIMULATED order service (a stand-in for the real one, never used in production)
 */
@ConfigurationProperties(prefix = "legacy.order-service")
public record LegacyProperties(String baseUrl, Duration connectTimeout, Duration readTimeout, Simulator simulator) {

    public LegacyProperties {
        baseUrl = baseUrl == null || baseUrl.isBlank() ? null : baseUrl;
        connectTimeout = connectTimeout == null ? Duration.ofMillis(200) : connectTimeout;
        readTimeout = readTimeout == null ? Duration.ofMillis(500) : readTimeout;
        simulator = simulator == null ? new Simulator(false, null, null, null, null, null) : simulator;
        if (connectTimeout.isNegative() || connectTimeout.isZero() || readTimeout.isNegative() || readTimeout.isZero()) {
            throw new IllegalArgumentException("legacy.order-service timeouts must be positive");
        }
    }

    /**
     * @param latency     base delay per call, standing in for the order database being loaded by browse traffic
     * @param jitter      extra random delay, uniform in [0, jitter]
     * @param failureRate share of calls answered with HTTP 503
     */
    public record Simulator(boolean enabled, Integer port, Integer threads, Duration latency, Duration jitter,
                            Double failureRate) {
        public Simulator {
            port = port == null ? 8090 : port;
            threads = threads == null ? 64 : threads;
            latency = latency == null ? Duration.ofMillis(80) : latency;
            jitter = jitter == null ? Duration.ofMillis(40) : jitter;
            failureRate = failureRate == null ? 0.0 : failureRate;
            if (port < 0 || threads < 1 || latency.isNegative() || jitter.isNegative()
                    || failureRate < 0 || failureRate > 1) {
                throw new IllegalArgumentException("legacy.order-service.simulator.* out of range");
            }
        }
    }
}
