package com.platform1.discount.legacy;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param baseUrl        the order service, an absolute http(s) URL; if empty, the in-process simulator's URL is used
 *                       (local and tests), and with neither the legacy path answers 503
 * @param connectTimeout fail fast when the order service is unreachable
 * @param readTimeout    upper bound on one call; the legacy path's latency can never exceed roughly this
 * @param maxConcurrent  bulkhead: at most this many order-service calls in flight per instance. Beyond it a request
 *                       fails at once with 503 instead of holding a web-server thread for up to the timeouts, so a
 *                       slow order service cannot take the threads that precomputed users need. Keep it well below
 *                       {@code server.tomcat.threads.max}.
 * @param simulator      the SIMULATED order service (a stand-in for the real one, never used in production)
 */
@ConfigurationProperties(prefix = "legacy.order-service")
public record LegacyProperties(String baseUrl, Duration connectTimeout, Duration readTimeout, Integer maxConcurrent,
                               Simulator simulator) {

    public LegacyProperties {
        baseUrl = baseUrl == null || baseUrl.isBlank() ? null : baseUrl;
        connectTimeout = connectTimeout == null ? Duration.ofMillis(200) : connectTimeout;
        readTimeout = readTimeout == null ? Duration.ofMillis(500) : readTimeout;
        maxConcurrent = maxConcurrent == null ? 50 : maxConcurrent;
        simulator = simulator == null ? new Simulator(false, null, null, null, null, null) : simulator;
        if (connectTimeout.isNegative() || connectTimeout.isZero() || readTimeout.isNegative() || readTimeout.isZero()
                || maxConcurrent < 1) {
            throw new IllegalArgumentException("legacy.order-service timeouts and max-concurrent must be positive");
        }
        if (baseUrl != null) {
            requireHttpUrl(baseUrl);
        }
    }

    /** A scheme-less value such as {@code orders:8080} would otherwise fail on every request, not at startup. */
    private static void requireHttpUrl(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("legacy.order-service.base-url is not a valid URL: " + url, e);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null) {
            throw new IllegalArgumentException(
                    "legacy.order-service.base-url must be an absolute http(s) URL with a host: " + url);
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
