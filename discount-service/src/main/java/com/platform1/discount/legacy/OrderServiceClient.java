package com.platform1.discount.legacy;

import com.platform1.discount.web.CorrelationIdFilter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.http.HttpClient;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.MDC;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * HTTP client for the order service, used only by the legacy read path.
 *
 * <ul>
 *   <li><b>Timeouts.</b> Connect 200 ms and read 500 ms by default: on a page view, a slow answer is as bad as none.</li>
 *   <li><b>No retries.</b> A retry would double the latency of a call that is already the slowest hop, and a
 *       struggling order service would get more load exactly when it can least take it.</li>
 *   <li><b>Bulkhead.</b> At most {@code max-concurrent} calls in flight. The call blocks a web-server thread, so
 *       without a limit a slow order service would hold every thread and stall precomputed users too. A call over the
 *       limit fails at once ({@code outcome=rejected}) instead of waiting.</li>
 *   <li><b>Circuit breaker.</b> After {@code breaker.failure-threshold} failures in a row the client stops calling
 *       for {@code breaker.open-for} and fails at once ({@code outcome=short_circuited}); then one trial call decides
 *       ({@link CircuitBreaker}). A dead order service then costs microseconds per request, not the read timeout,
 *       and gets no traffic while it recovers.</li>
 *   <li><b>Correlation.</b> The request's {@code X-Correlation-Id} is sent on, so the order service's logs can be
 *       joined to ours. The builder is Spring Boot's, so {@code http.client.requests} is recorded too.</li>
 * </ul>
 * Every failure, of any kind, surfaces as {@link LegacyLookupException} (a 503) and is timed as
 * {@code legacy.order.service{outcome=ok|error|rejected|short_circuited}}; {@code legacy.order.service.breaker.open}
 * is 1 while the breaker is not closed.
 */
public class OrderServiceClient {

    private final RestClient http;
    private final Supplier<String> baseUrl;
    private final Semaphore permits;
    private final Timer ok;
    private final Timer error;
    private final Timer rejected;
    private final Timer shortCircuited;
    private final CircuitBreaker breaker;

    public OrderServiceClient(Supplier<String> baseUrl, LegacyProperties props, RestClient.Builder builder,
                              MeterRegistry metrics) {
        this(baseUrl, props, builder, metrics, CircuitBreaker.defaults());
    }

    public OrderServiceClient(Supplier<String> baseUrl, LegacyProperties props, RestClient.Builder builder,
                              MeterRegistry metrics, CircuitBreaker breaker) {
        HttpClient jdk = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)   // plain HTTP: no h2c upgrade attempt on every new connection
                .connectTimeout(props.connectTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(props.readTimeout());
        this.http = builder.requestFactory(factory)
                .requestInterceptor((request, body, execution) -> {
                    String id = MDC.get(CorrelationIdFilter.MDC_KEY);
                    if (id != null) {
                        request.getHeaders().set(CorrelationIdFilter.HEADER, id);
                    }
                    return execution.execute(request, body);
                })
                .build();
        this.baseUrl = baseUrl;
        this.permits = new Semaphore(props.maxConcurrent());
        this.ok = timer(metrics, "ok");
        this.error = timer(metrics, "error");
        this.rejected = timer(metrics, "rejected");
        this.shortCircuited = timer(metrics, "short_circuited");
        this.breaker = breaker;
        io.micrometer.core.instrument.Gauge.builder("legacy.order.service.breaker.open", breaker,
                b -> b.state() == CircuitBreaker.State.CLOSED ? 0 : 1).register(metrics);
    }

    private static Timer timer(MeterRegistry metrics, String outcome) {
        return Timer.builder("legacy.order.service").tag("outcome", outcome).publishPercentileHistogram()
                .register(metrics);
    }

    public OrderHistory orders(String userId) {
        long started = System.nanoTime();
        if (!breaker.tryAcquire()) {
            shortCircuited.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            throw new LegacyLookupException("order service circuit open; not calling for user " + userId, null);
        }
        if (!permits.tryAcquire()) {
            breaker.onAbandoned();   // not a verdict on the order service: only give a HALF_OPEN trial slot back
            rejected.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            throw new LegacyLookupException("order service bulkhead full; not calling for user " + userId, null);
        }
        try {
            String base = baseUrl.get();
            if (base == null) {
                throw new IllegalStateException("legacy.order-service.base-url is not configured");
            }
            OrderHistory history = http.get().uri(base + "/users/{id}/orders", userId).retrieve().body(OrderHistory.class);
            breaker.onSuccess();
            ok.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            return history == null ? new OrderHistory(userId, null) : history;
        } catch (RuntimeException e) {
            // Any failure (I/O, 5xx, bad body, a malformed URL) is the dependency failing: a timed, retryable 503.
            breaker.onFailure();
            error.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            throw new LegacyLookupException("order service lookup failed for user " + userId, e);
        } finally {
            permits.release();
        }
    }
}
