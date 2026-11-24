package com.platform1.discount.legacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.entitlement.OrderStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real sockets against the simulator on a random local port; no Docker needed. */
class OrderServiceClientTest {

    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final LegacyProperties props = new LegacyProperties(null, Duration.ofMillis(200), Duration.ofMillis(300), null);
    private SimulatedOrderService sim;
    private OrderServiceClient client;

    @BeforeEach
    void start() throws Exception {
        sim = new SimulatedOrderService(new ObjectMapper(),
                new LegacyProperties.Simulator(true, 0, 4, Duration.ZERO, Duration.ZERO, 0.0));
        sim.start();
        client = new OrderServiceClient(sim::baseUrl, props, metrics);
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
        OrderServiceClient toDead = new OrderServiceClient(() -> deadUrl, props, metrics);
        long started = System.nanoTime();
        assertThatThrownBy(() -> toDead.orders("u1")).isInstanceOf(LegacyLookupException.class);
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1_500L);
    }

    @Test
    void aMissingBaseUrlIsAFailureNotANullPointer() {
        OrderServiceClient unconfigured = new OrderServiceClient(() -> null, props, metrics);
        assertThatThrownBy(() -> unconfigured.orders("u1")).isInstanceOf(LegacyLookupException.class)
                .hasRootCauseMessage("legacy.order-service.base-url is not configured");
    }
}
