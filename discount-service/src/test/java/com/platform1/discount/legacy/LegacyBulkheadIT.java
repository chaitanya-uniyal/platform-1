package com.platform1.discount.legacy;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.rollout.FeatureFlags;
import com.platform1.discount.rollout.Flag;
import com.platform1.discount.rollout.FlagState;
import com.platform1.discount.rollout.Flags;
import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A slow order service must not stall users who do not depend on it. Real Tomcat (random port) with only 8 worker
 * threads, a bulkhead of 4 legacy calls, and an order service slower than the 500 ms read timeout. While 24 legacy
 * requests are in flight, precomputed requests must still be fast.
 *
 * <p>Failure experiment: {@code -Dbulkhead.max=1000} removes the limit; then the legacy calls hold all 8 threads and
 * this test fails (the before/after is recorded in HANDBOOK, Phase 7).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.tomcat.threads.max=8", "legacy.order-service.read-timeout=500ms"})
@Import(TestcontainersConfig.class)
class LegacyBulkheadIT {

    private static final int LEGACY_REQUESTS = 24;

    @DynamicPropertySource
    static void bulkhead(DynamicPropertyRegistry registry) {
        registry.add("legacy.order-service.max-concurrent", () -> Integer.getInteger("bulkhead.max", 4));
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired FeatureFlags featureFlags;
    @Autowired SimulatedOrderService orderService;
    @Autowired MeterRegistry metrics;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @AfterEach
    void tearDown() {
        new Flags(jdbc, featureFlags).reset();
        orderService.setLatency(Duration.ofMillis(2), Duration.ZERO);
    }

    private record Result(int status, long millis) {}

    private Result evaluate(String user) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/discounts/evaluate"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"userId\":\"" + user + "\",\"items\":[{\"productId\":\"p1\",\"listPrice\":10.00}]}"))
                .build();
        long started = System.nanoTime();
        int status = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
        return new Result(status, (System.nanoTime() - started) / 1_000_000);
    }

    @Test
    void aSlowOrderServiceDoesNotStallPrecomputedUsers() throws Exception {
        FlagState half = new FlagState(50, false);
        List<String> legacyUsers = IntStream.range(0, 1_000).mapToObj(i -> "bh-" + i)
                .filter(u -> !half.includes(u, Flag.PRECOMPUTED_READ_PATH)).limit(LEGACY_REQUESTS).toList();
        List<String> precomputedUsers = IntStream.range(0, 1_000).mapToObj(i -> "bh-" + i)
                .filter(u -> half.includes(u, Flag.PRECOMPUTED_READ_PATH)).limit(8).toList();
        new Flags(jdbc, featureFlags).set(Flag.PRECOMPUTED_READ_PATH, 50, false);
        for (String u : precomputedUsers) {
            evaluate(u);   // warm the precomputed path (rules, cache) so only contention is measured below
        }
        orderService.setLatency(Duration.ofSeconds(2), Duration.ZERO);
        double rejectedBefore = metrics.timer("legacy.order.service", "outcome", "rejected").count();

        ExecutorService pool = Executors.newFixedThreadPool(LEGACY_REQUESTS);
        List<Future<Result>> legacy = new ArrayList<>();
        for (String u : legacyUsers) {
            legacy.add(pool.submit(() -> evaluate(u)));
        }
        Thread.sleep(150);   // the legacy wave is now in flight
        List<Long> precomputedMillis = new ArrayList<>();
        for (String u : precomputedUsers) {
            Result r = evaluate(u);
            assertThat(r.status()).isEqualTo(200);
            precomputedMillis.add(r.millis());
        }
        List<Result> legacyResults = new ArrayList<>();
        for (Future<Result> f : legacy) {
            legacyResults.add(f.get());
        }
        pool.shutdown();
        double rejected = metrics.timer("legacy.order.service", "outcome", "rejected").count() - rejectedBefore;
        System.out.printf("EXPERIMENT bulkhead max=%d precomputed_ms=%s legacy_status=%s legacy_ms=%s rejected=%.0f%n",
                Integer.getInteger("bulkhead.max", 4), precomputedMillis,
                legacyResults.stream().map(Result::status).toList(),
                legacyResults.stream().map(Result::millis).sorted().toList(), rejected);

        assertThat(legacyResults).allSatisfy(r -> assertThat(r.status()).isEqualTo(503));
        assertThat(rejected).isGreaterThanOrEqualTo(LEGACY_REQUESTS / 2.0);   // failed at once, no thread held
        assertThat(precomputedMillis).allSatisfy(ms -> assertThat(ms).isLessThan(250L));
    }
}
