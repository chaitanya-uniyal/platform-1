package com.platform1.discount.refresh.metrics;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Sends a {@link CycleOutcome} to a Prometheus Pushgateway when a work process ends. Prometheus pulls metrics from
 * processes that are up; a batch process that has exited has nothing to scrape, so its last state would vanish with it,
 * and an alert on FAILED shards would resolve the moment the process ended. The Pushgateway keeps the last pushed value
 * until the next push replaces it: the use the Prometheus documentation gives it ("the outcome of a service-level batch
 * job").
 *
 * <p>One group, {@code job="refresh_cycle"} with no instance label, replaced as a whole on every push (HTTP PUT): there
 * is one cycle outcome, not one per process, and every process pushes the cycle's state as the database has it. The
 * JDK's HTTP client and the text format by hand (a dozen lines): no client library for one PUT. A push must never fail
 * a cycle: short timeouts, and an error is a warning.
 */
@Component
public class OutcomePusher {

    static final String JOB_PATH = "/metrics/job/refresh_cycle";
    private static final Logger log = LoggerFactory.getLogger(OutcomePusher.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final MetricsProperties properties;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public OutcomePusher(MetricsProperties properties) {
        this.properties = properties;
    }

    public boolean enabled() {
        return properties.pushEnabled();
    }

    /** @return true if the Pushgateway accepted it; false if off or the push failed (logged) */
    public boolean push(CycleOutcome outcome) {
        if (!enabled()) {
            return false;
        }
        URI uri = URI.create(properties.pushgateway().replaceAll("/+$", "") + JOB_PATH);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(TIMEOUT)
                .header("Content-Type", MetricsEndpoint.CONTENT_TYPE)
                .PUT(HttpRequest.BodyPublishers.ofString(outcome.exposition())).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) {
                log.info("cycle outcome pushed to {} (cycle {}, failed shards {})", uri, outcome.cycleId(),
                        outcome.shards().failed());
                return true;
            }
            log.warn("cycle outcome push to {} answered {}: {}", uri, response.statusCode(), response.body().strip());
        } catch (IOException e) {
            log.warn("cycle outcome push to {} failed: {}", uri, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("cycle outcome push to {} interrupted", uri);
        }
        return false;
    }
}
