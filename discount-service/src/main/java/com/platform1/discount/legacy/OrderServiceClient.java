package com.platform1.discount.legacy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.http.HttpClient;
import java.util.function.Supplier;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * HTTP client for the order service, used only by the legacy read path.
 *
 * <p>Connect timeout 200 ms and read timeout 500 ms by default: on a page view, a slow answer is as bad as none. No
 * retries: a retry would double the latency of a call that is already the slowest hop, and a struggling order
 * service would get more load exactly when it can least take it. Failures surface as {@link LegacyLookupException}.
 * Timed as {@code legacy.order.service{outcome=ok|error}}.
 */
public class OrderServiceClient {

    private final RestClient http;
    private final Supplier<String> baseUrl;
    private final Timer ok;
    private final Timer error;

    public OrderServiceClient(Supplier<String> baseUrl, LegacyProperties props, MeterRegistry metrics) {
        HttpClient jdk = HttpClient.newBuilder().connectTimeout(props.connectTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(props.readTimeout());
        this.http = RestClient.builder().requestFactory(factory).build();
        this.baseUrl = baseUrl;
        this.ok = timer(metrics, "ok");
        this.error = timer(metrics, "error");
    }

    private static Timer timer(MeterRegistry metrics, String outcome) {
        return Timer.builder("legacy.order.service").tag("outcome", outcome).publishPercentileHistogram()
                .register(metrics);
    }

    public OrderHistory orders(String userId) {
        long started = System.nanoTime();
        try {
            String base = baseUrl.get();
            if (base == null) {
                throw new IllegalStateException("legacy.order-service.base-url is not configured");
            }
            OrderHistory history = http.get().uri(base + "/users/{id}/orders", userId).retrieve().body(OrderHistory.class);
            ok.record(System.nanoTime() - started, java.util.concurrent.TimeUnit.NANOSECONDS);
            return history == null ? new OrderHistory(userId, null) : history;
        } catch (RestClientException | IllegalStateException e) {
            error.record(System.nanoTime() - started, java.util.concurrent.TimeUnit.NANOSECONDS);
            throw new LegacyLookupException("order service lookup failed for user " + userId, e);
        }
    }
}
