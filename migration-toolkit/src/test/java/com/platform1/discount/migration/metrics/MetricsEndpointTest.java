package com.platform1.discount.migration.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class MetricsEndpointTest {

    final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    final HttpClient http = HttpClient.newHttpClient();

    MetricsEndpoint endpoint(int port) {
        return endpoint(registry, port);
    }

    static MetricsEndpoint endpoint(PrometheusMeterRegistry registry, int port) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (registry != null) {
            beans.addBean("registry", registry);
        }
        return new MetricsEndpoint(beans.getBeanProvider(PrometheusMeterRegistry.class), new MetricsProperties("127.0.0.1", port));
    }

    HttpResponse<String> send(int port, String method) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/metrics"))
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void servesTheRegistryInPrometheusFormat() throws Exception {
        registry.counter("parity.sampled", "side", "old").increment(3);
        try (MetricsEndpoint endpoint = endpoint(0)) {
            int port = endpoint.start().orElseThrow();
            assertThat(endpoint.start()).hasValue(port);                       // idempotent

            HttpResponse<String> r = send(port, "GET");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.headers().firstValue("Content-Type")).hasValue(MetricsEndpoint.CONTENT_TYPE);
            assertThat(r.body()).contains("parity_sampled_total{side=\"old\"} 3.0");
            assertThat(send(port, "POST").statusCode()).isEqualTo(405);
        }
    }

    @Test
    void aTakenPortIsAWarningNotAFailure() {
        try (MetricsEndpoint first = endpoint(0)) {
            int port = first.start().orElseThrow();
            try (MetricsEndpoint second = endpoint(port)) {
                assertThat(second.start()).isEmpty();
            }
        }
    }

    @Test
    void aNegativePortTurnsItOff() {
        try (MetricsEndpoint off = endpoint(-1)) {
            assertThat(off.start()).isEmpty();
        }
    }

    @Test
    void withoutAPrometheusRegistryItStaysOff() {   // @SpringBootTest turns metrics export off
        try (MetricsEndpoint none = endpoint(null, 0)) {
            assertThat(none.start()).isEmpty();
        }
    }

    @Test
    void rejectsInvalidSettings() {
        assertThatThrownBy(() -> new MetricsProperties(" ", 9464)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetricsProperties("127.0.0.1", 70_000)).isInstanceOf(IllegalArgumentException.class);
    }
}
