package com.platform1.discount.rollout;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.OrderStatus;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.legacy.OrderHistory;
import com.platform1.discount.legacy.SimulatedOrderService;
import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * EXPERIMENT, not part of the default build. Run explicitly:
 *   mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=RolloutRehearsalExperiment
 * It does NOT assert: it measures. Users, orders and latencies are SYNTHETIC; the order service is SIMULATED with
 * 80 ms + 0-40 ms per call (the default simulator settings). Output lines start with "EXPERIMENT rollout" and go to
 * target/experiments/rollout-rehearsal.csv.
 *
 * <p>Population (seeded): 40% new users, 40% users whose orders are all PLACED and already reflected in their
 * entitlement, 8% whose only order was CANCELLED, 2% with one unlinked guest order (both: ADR 0001 says first-time,
 * the legacy definition says not), 10% "lagging" users whose newest order has not reached the entitlement yet.
 * For every user the generator also PREDICTS whether the two paths' entitlements disagree and why (cancelled-only and
 * guest: {@code cause=definition}; lagging: {@code cause=unexpected}), so the shadow's mismatch counts can be checked
 * against an exact expectation. The served split is OBSERVED on the server ({@code discount.evaluate{path}} counts)
 * and compared with the bucketing prediction.
 *
 * <p>Phases: (1) shadow at 0%; (2) canary 1, 5, 25, 50, 100 with shadow on; (3) at 25%, the order service degrades
 * (30% of calls fail); (4) kill switch: an UPDATE to 0% WITHOUT invalidating the cache, timing how long until a probe
 * request is served by legacy, with the change landing 0, 0.7, 1.4, 2.1 and 4.2 s after the last flag load.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "legacy.order-service.read-timeout=500ms")
@Import(TestcontainersConfig.class)
class RolloutRehearsalExperiment {

    private static final int USERS = Integer.getInteger("rehearsal.users", 5_000);
    private static final int THREADS = 16;
    private static final long SEED = 20261124L;

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired FeatureFlags featureFlags;
    @Autowired SimulatedOrderService orderService;
    @Autowired EntitlementRepository entitlements;
    @Autowired MeterRegistry metrics;

    private final List<String> csv = new ArrayList<>(List.of("ts,phase,rollout_pct,shadow,measure,value,detail"));
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    /** @param predictedCause null if the paths should agree, else "definition" or "unexpected" */
    private record SimUser(String id, String kind, String predictedCause) {
        boolean predictedMismatch() {
            return predictedCause != null;
        }
    }

    private record Call(String user, boolean precomputed, int status, long nanos) {}

    @Test
    void rehearse() throws Exception {
        orderService.setLatency(Duration.ofMillis(80), Duration.ofMillis(40));
        Flags flags = new Flags(jdbc, featureFlags);
        List<SimUser> users = population();
        long predicted = users.stream().filter(SimUser::predictedMismatch).count();
        emit("population", 0, false, "predicted_mismatches", predicted, kinds(users));

        flags.set(Flag.PRECOMPUTED_READ_PATH, 0, true);
        runPhase("shadow", 0, true, users);

        for (int pct : new int[] {1, 5, 25, 50, 100}) {
            flags.set(Flag.PRECOMPUTED_READ_PATH, pct, true);
            runPhase("canary", pct, true, users);
        }

        flags.set(Flag.PRECOMPUTED_READ_PATH, 25, true);
        orderService.setFailureRate(0.30);
        runPhase("degraded-order-service", 25, true, users);
        orderService.setFailureRate(0.0);

        int rep = 1;
        for (long offsetMs : new long[] {0, 700, 1_400, 2_100, 4_200}) {
            killSwitch(flags, rep++, offsetMs);
        }

        flags.reset();
        orderService.setLatency(Duration.ofMillis(2), Duration.ZERO);
        Path out = Path.of("target/experiments/rollout-rehearsal.csv");
        Files.createDirectories(out.getParent());
        Files.write(out, csv);
    }

    private List<SimUser> population() {
        List<SimUser> users = new ArrayList<>();
        Instant now = Instant.now();
        for (int i = 0; i < USERS; i++) {
            SplittableRandom rng = new SplittableRandom(SEED * 1_000_003L + i);
            String id = String.format("rr-u%05d", i);
            double r = rng.nextDouble();
            List<OrderHistory.Order> orders = new ArrayList<>();
            int countable;           // what the precomputed entitlement (ADR 0001, possibly lagging) says
            String kind;
            if (r < 0.40) {
                kind = "new";
                countable = 0;
            } else if (r < 0.80) {
                kind = "consistent";
                countable = 1 + rng.nextInt(12);
                for (int k = 0; k < countable; k++) {
                    orders.add(new OrderHistory.Order(id + "-o" + k, OrderStatus.PLACED, true));
                }
            } else if (r < 0.88) {
                kind = "cancelled-only";
                countable = 0;
                orders.add(new OrderHistory.Order(id + "-c", OrderStatus.CANCELLED, true));
            } else if (r < 0.90) {
                kind = "guest-unlinked";
                countable = 0;
                orders.add(new OrderHistory.Order(id + "-g", OrderStatus.PLACED, false));
            } else {
                kind = "lagging";
                countable = rng.nextInt(12);
                for (int k = 0; k <= countable; k++) {   // one more order than the entitlement knows about
                    orders.add(new OrderHistory.Order(id + "-o" + k, OrderStatus.PLACED, true));
                }
            }
            orderService.put(id, orders);
            if (!kind.equals("new")) {
                entitlements.upsertIfNewer(new Entitlement(id, countable == 0,
                        RepeatTier.fromCountableOrders(countable), 1, now));
            }
            // Legacy counts every order; the precomputed entitlement says `countable`. They disagree iff the derived
            // (first order, tier) differ; the cause is the definition unless the precomputed side is just behind.
            boolean disagree = (orders.isEmpty() != (countable == 0))
                    || RepeatTier.fromCountableOrders(orders.size()) != RepeatTier.fromCountableOrders(countable);
            users.add(new SimUser(id, kind, !disagree ? null : kind.equals("lagging") ? "unexpected" : "definition"));
        }
        return users;
    }

    private static String kinds(List<SimUser> users) {
        var counts = new java.util.TreeMap<String, Long>();
        users.forEach(u -> counts.merge(u.kind(), 1L, Long::sum));
        return counts.toString().replace(",", ";");
    }

    private void runPhase(String phase, int pct, boolean shadow, List<SimUser> users) throws Exception {
        java.util.Map<String, Double> reasonsBefore = byReason();
        double mismatchBefore = mismatches(), comparisonsBefore = counter("discount.shadow.comparisons");
        double skippedBefore = counter("discount.shadow.skipped"), errorsBefore = counter("discount.shadow.errors");
        long servedPrecomputedBefore = served("precomputed"), servedLegacyBefore = served("legacy");
        List<Call> calls = Collections.synchronizedList(new ArrayList<>());
        FlagState state = new FlagState(pct, shadow);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<Future<?>> tasks = new ArrayList<>();
        for (SimUser u : users) {
            tasks.add(pool.submit(() -> {
                calls.add(call(u.id(), state.includes(u.id(), Flag.PRECOMPUTED_READ_PATH)));
                return null;
            }));
        }
        for (Future<?> f : tasks) {
            f.get();
        }
        pool.shutdown();
        Thread.sleep(1_000);   // let the shadow pool finish
        long legacyServed = calls.stream().filter(c -> !c.precomputed()).count();
        List<SimUser> shadowed = users.stream().filter(u -> !state.includes(u.id(), Flag.PRECOMPUTED_READ_PATH)).toList();
        long expectedMismatches = shadowed.stream().filter(SimUser::predictedMismatch).count();
        long expectedDefinition = shadowed.stream().filter(u -> "definition".equals(u.predictedCause())).count();
        long observedPrecomputed = served("precomputed") - servedPrecomputedBefore;
        long observedLegacy = served("legacy") - servedLegacyBefore;
        emit(phase, pct, shadow, "served_precomputed_share", calls.size() - legacyServed, "of " + calls.size()
                + " predicted by bucket");
        emit(phase, pct, shadow, "observed_served_precomputed", observedPrecomputed, "legacy=" + observedLegacy
                + " (server discount.evaluate{path} counts) matches_prediction="
                + (observedPrecomputed == calls.size() - legacyServed && observedLegacy == legacyServed));
        emit(phase, pct, shadow, "shadow_comparisons", counter("discount.shadow.comparisons") - comparisonsBefore,
                "legacy-served=" + legacyServed);
        emit(phase, pct, shadow, "shadow_mismatches", mismatches() - mismatchBefore,
                "predicted=" + expectedMismatches + " (definition=" + expectedDefinition + " unexpected="
                        + (expectedMismatches - expectedDefinition) + ") skipped=" + (counter("discount.shadow.skipped") - skippedBefore)
                        + " errors=" + (counter("discount.shadow.errors") - errorsBefore));
        java.util.Map<String, Double> reasonsAfter = byReason();
        emit(phase, pct, shadow, "shadow_mismatch_by_reason", mismatches() - mismatchBefore,
                reasonsAfter.keySet().stream().map(k -> k + "=" + (long) (reasonsAfter.get(k)
                        - reasonsBefore.getOrDefault(k, 0.0))).collect(java.util.stream.Collectors.joining(" ")));
        for (boolean precomputed : new boolean[] {true, false}) {
            List<Call> path = calls.stream().filter(c -> c.precomputed() == precomputed).toList();
            if (path.isEmpty()) {
                continue;
            }
            String name = precomputed ? "precomputed" : "legacy";
            long errors = path.stream().filter(c -> c.status() != 200).count();
            long[] ms = path.stream().mapToLong(Call::nanos).sorted().toArray();
            emit(phase, pct, shadow, name + "_errors", errors, "of " + path.size() + " (non-200)");
            emit(phase, pct, shadow, name + "_latency_ms", ms[ms.length / 2] / 1e6,
                    String.format("p50=%.1f p95=%.1f p99=%.1f client-side incl. loopback HTTP",
                            ms[ms.length / 2] / 1e6, ms[(int) (ms.length * 0.95)] / 1e6,
                            ms[Math.min(ms.length - 1, (int) (ms.length * 0.99))] / 1e6));
        }
    }

    private Call call(String user, boolean precomputed) throws IOException, InterruptedException {
        StringBuilder items = new StringBuilder();
        for (int k = 0; k < 40; k++) {
            items.append(k == 0 ? "" : ",").append("{\"productId\":\"sku-").append(k).append("\",\"listPrice\":19.99}");
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/discounts/evaluate"))
                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"userId\":\"" + user + "\",\"items\":[" + items + "]}"))
                .build();
        long started = System.nanoTime();
        HttpResponse<Void> res = http.send(req, HttpResponse.BodyHandlers.discarding());
        return new Call(user, precomputed, res.statusCode(), System.nanoTime() - started);
    }

    /** UPDATE the row like an operator would (no invalidate) and time until a probe is served by legacy. */
    private void killSwitch(Flags flags, int rep, long offsetMs) throws Exception {
        flags.set(Flag.PRECOMPUTED_READ_PATH, 100, false);   // start from a freshly loaded 100%
        call("rr-probe", true);
        Thread.sleep(offsetMs);                               // where in the refresh window the change lands
        jdbc.sql("UPDATE feature_flags SET rollout_pct = 0 WHERE flag_key = :k")
                .param("k", Flag.PRECOMPUTED_READ_PATH.key()).update();
        long changed = System.nanoTime();
        int probes = 0;
        while (System.nanoTime() - changed < Duration.ofSeconds(30).toNanos()) {
            long before = orderService.calls();
            call("rr-probe", true);
            probes++;
            if (orderService.calls() > before) {
                break;   // served by legacy
            }
            Thread.sleep(50);
        }
        emit("kill-switch", 0, false, "seconds_until_legacy", (System.nanoTime() - changed) / 1e9,
                "rep=" + rep + " change_after_load_ms=" + offsetMs + " probes=" + probes + " probe_gap=50ms"
                        + " refresh-after=5s");
    }

    private long served(String path) {
        var t = metrics.find("discount.evaluate").tag("path", path).timer();
        return t == null ? 0 : t.count();
    }

    private double counter(String name) {
        var c = metrics.find(name).counter();
        return c == null ? 0 : c.count();
    }

    private java.util.Map<String, Double> byReason() {
        java.util.Map<String, Double> m = new java.util.TreeMap<>();
        metrics.find("discount.shadow.mismatch").counters()
                .forEach(c -> m.put(c.getId().getTag("reason") + "/" + c.getId().getTag("cause"), c.count()));
        return m;
    }

    private double mismatches() {
        return metrics.find("discount.shadow.mismatch").counters().stream().mapToDouble(c -> c.count()).sum();
    }

    private void emit(String phase, int pct, boolean shadow, String measure, double value, String detail) {
        System.out.printf("EXPERIMENT rollout %s pct=%d shadow=%s %s=%.3f (%s)%n", phase, pct, shadow, measure, value,
                detail);
        csv.add(String.join(",", Instant.now().toString(), phase, String.valueOf(pct), String.valueOf(shadow), measure,
                String.valueOf(value), "\"" + detail + "\""));
    }
}
