package com.platform1.discount.legacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.entitlement.OrderStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.web.client.RestClient;

/** Real sockets against the simulator on a random local port; no Docker needed. */
class OrderServiceClientTest {

    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final LegacyProperties props = new LegacyProperties(null, Duration.ofMillis(200), Duration.ofMillis(300), 2, null);
    private SimulatedOrderService sim;
    private OrderServiceClient client;

    @BeforeEach
    void start() throws Exception {
        sim = new SimulatedOrderService(new ObjectMapper(),
                new LegacyProperties.Simulator(true, 0, 4, Duration.ZERO, Duration.ZERO, 0.0));
        sim.start();
        client = new OrderServiceClient(sim::baseUrl, props, RestClient.builder(), metrics);
    }

    @AfterEach
    void stop() {
        sim.stop();
    }

    @Test
    void returnsTheSeededOrdersAndNoOrdersForAnUnknownUser() {
        sim.put("u1", List.of(new OrderHistory.Order("o1", OrderStatus.PLACED, true),
                new OrderHistory.Order("o2", OrderStatus.CANCELLED, true)));
        assertThat(client.orders("u1").orders()).extracting(OrderHistory.Order::status)
                .containsExactly(OrderStatus.PLACED, OrderStatus.CANCELLED);
        assertThat(client.orders("nobody").orders()).isEmpty();
        assertThat(metrics.timer("legacy.order.service", "outcome", "ok").count()).isEqualTo(2);
    }

    @Test
    void aSlowAnswerIsCutOffByTheReadTimeout() {
        sim.setLatency(Duration.ofSeconds(2), Duration.ZERO);
        long started = System.nanoTime();
        assertThatThrownBy(() -> client.orders("u1")).isInstanceOf(LegacyLookupException.class);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertThat(elapsedMs).isBetween(250L, 1_500L);   // the 300 ms read timeout, not the 2 s latency
        assertThat(metrics.timer("legacy.order.service", "outcome", "error").count()).isEqualTo(1);
    }

    @Test
    void a503IsAFailure() {
        sim.setFailureRate(1.0);
        assertThatThrownBy(() -> client.orders("u1")).isInstanceOf(LegacyLookupException.class);
    }

    @Test
    void anUnreachableServiceFailsFast() {
        String deadUrl = sim.baseUrl();
        sim.stop();
        OrderServiceClient toDead = new OrderServiceClient(() -> deadUrl, props, RestClient.builder(), metrics);
        long started = System.nanoTime();
        assertThatThrownBy(() -> toDead.orders("u1")).isInstanceOf(LegacyLookupException.class);
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1_500L);
    }

    @Test
    void afterRepeatedFailuresTheCircuitOpensAndCallsFailWithoutTheNetwork() {
        sim.setFailureRate(1.0);
        OrderServiceClient guarded = new OrderServiceClient(sim::baseUrl, props, RestClient.builder(), metrics,
                new CircuitBreaker(2, Duration.ofMinutes(1), System::nanoTime));
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> guarded.orders("u1")).isInstanceOf(LegacyLookupException.class);
        }
        long shortCircuitedBefore = metrics.timer("legacy.order.service", "outcome", "short_circuited").count();
        sim.setFailureRate(0.0);                       // even a recovered service is not called while the circuit is open
        assertThatThrownBy(() -> guarded.orders("u1")).isInstanceOf(LegacyLookupException.class)
                .hasMessageContaining("circuit open");
        assertThat(metrics.timer("legacy.order.service", "outcome", "short_circuited").count()).isEqualTo(shortCircuitedBefore + 1);
    }

    @Test
    void aMissingBaseUrlIsAFailureNotANullPointer() {
        OrderServiceClient unconfigured = new OrderServiceClient(() -> null, props, RestClient.builder(), metrics);
        assertThatThrownBy(() -> unconfigured.orders("u1")).isInstanceOf(LegacyLookupException.class)
                .hasRootCauseMessage("legacy.order-service.base-url is not configured");
    }

    @Test
    void aMalformedBaseUrlIsATimed503NotA500() {
        OrderServiceClient bad = new OrderServiceClient(() -> "localhost:8090", props, RestClient.builder(), metrics);
        assertThatThrownBy(() -> bad.orders("u1")).isInstanceOf(LegacyLookupException.class);
        assertThat(metrics.timer("legacy.order.service", "outcome", "error").count()).isEqualTo(1);
    }

    @Test
    void aMalformedBaseUrlIsRejectedAtStartup() {
        for (String url : List.of("orders:8080", "ftp://orders", "http://bad_host:8080", "http://")) {
            assertThatThrownBy(() -> new LegacyProperties(url, null, null, null, null))
                    .as(url).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(new LegacyProperties("http://orders:8080", null, null, null, null).baseUrl())
                .isEqualTo("http://orders:8080");
    }

    @Test
    void overTheBulkheadACallFailsAtOnceWithoutCallingTheService() throws Exception {
        sim.setLatency(Duration.ofMillis(250), Duration.ZERO);   // under the 300 ms read timeout
        var first = CompletableFuture.runAsync(() -> client.orders("a"));
        var second = CompletableFuture.runAsync(() -> client.orders("b"));
        Thread.sleep(100);                                          // both permits (2) are now held
        long calls = sim.calls();
        long started = System.nanoTime();
        assertThatThrownBy(() -> client.orders("c")).isInstanceOf(LegacyLookupException.class)
                .hasMessageContaining("bulkhead");
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(50L);
        assertThat(sim.calls()).isEqualTo(calls);
        first.get(2, TimeUnit.SECONDS);
        second.get(2, TimeUnit.SECONDS);
        assertThat(metrics.timer("legacy.order.service", "outcome", "rejected").count()).isEqualTo(1);
        client.orders("d");                                         // permits are released afterwards
        assertThat(metrics.timer("legacy.order.service", "outcome", "ok").count()).isEqualTo(3);
    }

    @Test
    void theCorrelationIdIsSentToTheOrderService() {
        MDC.put("correlationId", "corr-123");
        try {
            client.orders("u1");
        } finally {
            MDC.remove("correlationId");
        }
        assertThat(sim.lastCorrelationId()).isEqualTo("corr-123");
    }
}
