package com.platform1.discount.refresh.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class MetricsEndpointTest {

    static final Duration FIVE_S = Duration.ofSeconds(5);
    static final Duration DAY = Duration.ofDays(1);

    final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    final HttpClient http = HttpClient.newHttpClient();

    static MetricsProperties properties(int port, String pushgateway) {
        return new MetricsProperties("127.0.0.1", port, FIVE_S, pushgateway, DAY);
    }

    static MetricsEndpoint endpoint(PrometheusMeterRegistry registry, int port) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (registry != null) {
            beans.addBean("registry", registry);
        }
        return new MetricsEndpoint(beans.getBeanProvider(PrometheusMeterRegistry.class), properties(port, ""));
    }

    HttpResponse<String> send(int port, String method) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/metrics"))
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void servesTheRegistryInPrometheusFormat() throws Exception {
        registry.counter("refresh.rows.written").increment(3);
        try (MetricsEndpoint endpoint = endpoint(registry, 0)) {
            int port = endpoint.start().orElseThrow();
            assertThat(endpoint.start()).hasValue(port);                       // idempotent

            HttpResponse<String> r = send(port, "GET");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.headers().firstValue("Content-Type")).hasValue(MetricsEndpoint.CONTENT_TYPE);
            assertThat(r.body()).contains("refresh_rows_written_total 3.0");
            assertThat(send(port, "POST").statusCode()).isEqualTo(405);
        }
    }

    @Test
    void aTakenPortIsAWarningNotAFailure() {
        try (MetricsEndpoint first = endpoint(registry, 0)) {
            int port = first.start().orElseThrow();
            try (MetricsEndpoint second = endpoint(registry, port)) {
                assertThat(second.start()).isEmpty();
            }
        }
    }

    @Test
    void aNegativePortOrNoPrometheusRegistryTurnsItOff() {
        try (MetricsEndpoint off = endpoint(registry, -1); MetricsEndpoint none = endpoint(null, 0)) {
            assertThat(off.start()).isEmpty();
            assertThat(none.start()).isEmpty();
        }
    }

    @Test
    void rejectsInvalidSettings() {
        assertThatCode(() -> properties(9466, " http://localhost:9091/ ")).doesNotThrowAnyException();
        assertThatCode(() -> properties(9466, "https://pushgateway.example:9091")).doesNotThrowAnyException();
        assertThat(properties(9466, null).pushEnabled()).isFalse();
        assertThat(properties(9466, " ").pushEnabled()).isFalse();
        assertThatThrownBy(() -> new MetricsProperties(" ", 9466, FIVE_S, "", DAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(70_000, "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetricsProperties("127.0.0.1", 9466, Duration.ZERO, "", DAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetricsProperties("127.0.0.1", 9466, null, "", DAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetricsProperties("127.0.0.1", 9466, FIVE_S, "", Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetricsProperties("127.0.0.1", 9466, FIVE_S, "", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetricsProperties(null, 9466, FIVE_S, "", DAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetricsProperties("127.0.0.1", 9466, Duration.ofSeconds(-5), "", DAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetricsProperties("127.0.0.1", 9466, FIVE_S, "", Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(9466, "http:///metrics")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(9466, "localhost:9091")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(9466, "ftp://localhost:9091")).isInstanceOf(IllegalArgumentException.class);
    }
}
