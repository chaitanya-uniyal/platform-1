package com.platform1.discount.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.support.TestcontainersConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

/**
 * The series Phase 8 reads to find a bottleneck are really exported, through real Tomcat and real Redis: the whole
 * request as buckets, Tomcat's thread pool, Redis command latency as buckets, and lookups next to loads.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability   // tests disable the Prometheus endpoint unless asked
@Import(TestcontainersConfig.class)
class LoadMetricsIT {

    @LocalServerPort int port;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private String send(HttpRequest.Builder req) throws Exception {
        HttpResponse<String> res = http.send(req.timeout(Duration.ofSeconds(5)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        return res.body();
    }

    @Test
    void theBottleneckSeriesAreExported() throws Exception {
        URI evaluate = URI.create("http://localhost:" + port + "/v1/discounts/evaluate");
        for (String user : new String[] {"lm-1", "lm-1", "lm-2"}) {   // a miss, a hit, a miss
            send(HttpRequest.newBuilder(evaluate).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"userId\":\"" + user + "\",\"items\":[{\"productId\":\"p1\",\"listPrice\":10.00}]}")));
        }

        String scrape = send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/prometheus")));

        assertThat(scrape)
                .containsPattern("http_server_requests_seconds_bucket\\{[^}]*uri=\"/v1/discounts/evaluate\"")
                .contains("tomcat_threads_busy_threads")
                .contains("tomcat_threads_config_max_threads")
                .containsPattern("lettuce_command_completion_seconds_bucket\\{[^}]*command=\"GET\"")
                .contains("entitlement_lookups_total")
                .containsPattern("entitlement_db_load_seconds_count(\\{[^}]*})? [1-9]");
        // One item per request, three requests: counted once per rule per request through the cached counter.
        double items = scrape.lines().filter(l -> l.startsWith("discount_items_evaluated_total{"))
                .mapToDouble(l -> Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1))).sum();
        assertThat(items).isEqualTo(3.0);
    }
}
