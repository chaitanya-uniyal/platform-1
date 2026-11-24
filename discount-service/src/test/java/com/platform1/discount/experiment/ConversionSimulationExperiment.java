package com.platform1.discount.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * EXPERIMENT, not part of the default build (the name does not match *IT/*Test). Run explicitly:
 * <pre>
 *   mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=ConversionSimulationExperiment \
 *       -Dsim.scenario=ab -Dsim.users=20000 -Dsim.seed=20261124
 * </pre>
 * It does NOT assert: it generates data. Everything is SYNTHETIC: users, pages, behaviour and orders.
 *
 * <p>The real service runs on a random port against real PostgreSQL and Redis. Each synthetic user is new (eligible
 * for the first-order discount) and views one page of 40 products over HTTP; 10% of users are deal-seekers whose
 * page also contains {@code promo-sku-1} (campaign rule, 30%). The user converts with probability
 * {@code 0.04 + 0.003 * d (+0.03 for deal-seekers)}, where {@code d} is the highest discount percent the API actually
 * returned (0 if the request failed). The conversion model never reads the variant name: a variant changes
 * conversion only if the service really changed the prices. With the seeded rules that gives 10.0% for control
 * (d = 20), 11.5% for a 25% treatment, and 16.0% for deal-seekers in either arm.
 *
 * <p>Scenarios: {@code aa} (two identical variants), {@code ab} (treatment: first-order 25%), {@code ab-broken}
 * (treatment also overrides the campaign rule with the typo {@code "35%"}). Outputs in target/experiments/:
 * {@code sim-<scenario>-exposures.csv} (exported from exposure_log), {@code sim-<scenario>-orders.csv}, and one
 * summary line per run appended to {@code conversion-sim.csv}. The analysis command is printed at the end.
 *
 * <p>Randomness is one SplittableRandom per user, seeded from (seed, user index), so a run is reproducible
 * regardless of thread scheduling.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class ConversionSimulationExperiment {

    private static final Map<String, String> SCENARIOS = Map.of(
            "aa", """
                    [{"name":"control","weight":50},{"name":"control-b","weight":50}]""",
            "ab", """
                    [{"name":"control","weight":50},
                     {"name":"treatment","weight":50,"overrides":{"first-order-default":{"percent":25}}}]""",
            "ab-broken", """
                    [{"name":"control","weight":50},
                     {"name":"treatment","weight":50,"overrides":{"first-order-default":{"percent":25},
                                                                  "campaign-demo":{"percent":"35%"}}}]""");
    private static final double DEAL_SEEKER_SHARE = 0.10;
    private static final int ITEMS = 40;

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ExperimentCatalog catalog;
    @Autowired ExposureLogger exposures;
    @Autowired MeterRegistry metrics;
    @Autowired ObjectMapper json;

    private record Outcome(String user, String assigned, int status, String servedVariant, BigDecimal maxPercent,
                           boolean dealSeeker, boolean converted, Instant orderTs) {}

    @Test
    void simulate() throws Exception {
        String scenario = System.getProperty("sim.scenario", "ab");
        int users = Integer.getInteger("sim.users", 20_000);
        long seed = Long.getLong("sim.seed", 20261124L);
        int threads = Integer.getInteger("sim.threads", 16);
        int traffic = Integer.getInteger("sim.traffic", 100);
        String variants = SCENARIOS.get(scenario);
        if (variants == null) {
            throw new IllegalArgumentException("sim.scenario must be one of " + SCENARIOS.keySet());
        }
        String experimentId = "sim-" + scenario;

        Experiments experiments = new Experiments(jdbc, catalog, exposures);
        experiments.deleteAll();
        experiments.insert(experimentId, variants, traffic, "RUNNING");
        boolean served = catalog.running().isPresent();
        // The same buckets the service uses (overrides do not affect assignment), so even failed requests and
        // refused experiments can be attributed to the variant the user WOULD be in.
        List<String> names = json.readTree(variants).findValuesAsText("name");
        Experiment assignmentModel = new Experiment(experimentId, "model",
                List.of(Variant.control(names.get(0), 50), Variant.control(names.get(1), 50)), traffic,
                ExperimentStatus.RUNNING);

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        URI uri = URI.create("http://localhost:" + port + "/v1/discounts/evaluate");
        List<Outcome> outcomes = Collections.synchronizedList(new ArrayList<>(users));
        AtomicInteger transportErrors = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        long started = System.nanoTime();
        List<Future<?>> tasks = new ArrayList<>();
        for (int i = 0; i < users; i++) {
            int index = i;
            tasks.add(pool.submit(() -> {
                try {
                    outcomes.add(simulateUser(http, uri, scenario, seed, index, assignmentModel));
                } catch (IOException | InterruptedException e) {
                    transportErrors.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : tasks) {
            f.get();
        }
        pool.shutdown();
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        exposures.flush();

        Path dir = Path.of("target/experiments");
        Files.createDirectories(dir);
        Path exposuresCsv = dir.resolve("sim-" + scenario + "-exposures.csv");
        Path ordersCsv = dir.resolve("sim-" + scenario + "-orders.csv");
        writeExposures(experimentId, exposuresCsv);
        writeOrders(outcomes, ordersCsv);
        report(scenario, experimentId, users, seed, traffic, served, outcomes, transportErrors.get(), elapsedMs,
                exposuresCsv, ordersCsv, dir);
        experiments.deleteAll();
    }

    private Outcome simulateUser(HttpClient http, URI uri, String scenario, long seed, int index,
                                 Experiment assignmentModel) throws IOException, InterruptedException {
        SplittableRandom rng = new SplittableRandom(seed * 1_000_003L + index);
        String user = String.format("sim-%s-u%06d", scenario, index);
        boolean dealSeeker = rng.nextDouble() < DEAL_SEEKER_SHARE;
        StringBuilder items = new StringBuilder();
        for (int k = 0; k < ITEMS; k++) {
            String product = dealSeeker && k == 0 ? "promo-sku-1" : "sku-" + k;
            items.append(k == 0 ? "" : ",").append("{\"productId\":\"").append(product)
                    .append("\",\"listPrice\":").append(10 + k).append(".99}");
        }
        String body = "{\"userId\":\"" + user + "\",\"items\":[" + items + "]}";
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());

        BigDecimal maxPercent = BigDecimal.ZERO;
        String servedVariant = null;
        if (response.statusCode() == 200) {
            JsonNode root = json.readTree(response.body());
            for (JsonNode item : root.get("items")) {
                maxPercent = maxPercent.max(new BigDecimal(item.get("discountPercent").asText()));
            }
            JsonNode experiment = root.get("experiment");
            servedVariant = experiment == null ? null : experiment.get("variant").asText();
        }
        double p = 0.04 + 0.003 * maxPercent.doubleValue() + (dealSeeker ? 0.03 : 0.0);
        boolean converted = rng.nextDouble() < p;
        String assigned = assignmentModel.assign(user).map(Variant::name).orElse("-");
        return new Outcome(user, assigned, response.statusCode(), servedVariant, maxPercent, dealSeeker, converted,
                converted ? Instant.now().plusSeconds(60) : null);
    }

    private void writeExposures(String experimentId, Path out) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("user_id,experiment_id,variant,ts");
        jdbc.sql("SELECT user_id, experiment_id, variant, ts FROM exposure_log WHERE experiment_id = :id ORDER BY user_id")
                .param("id", experimentId)
                .query((rs, n) -> rs.getString(1) + "," + rs.getString(2) + "," + rs.getString(3) + ","
                        + rs.getObject(4, OffsetDateTime.class).toInstant())
                .list().forEach(lines::add);
        Files.write(out, lines);
    }

    private static void writeOrders(List<Outcome> outcomes, Path out) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("user_id,order_id,ts");
        outcomes.stream().filter(Outcome::converted).sorted((a, b) -> a.user().compareTo(b.user()))
                .forEach(o -> lines.add(o.user() + ",o-" + o.user() + "," + o.orderTs()));
        Files.write(out, lines);
    }

    private void report(String scenario, String experimentId, int users, long seed, int traffic, boolean served,
                        List<Outcome> outcomes, int transportErrors, long elapsedMs, Path exposuresCsv,
                        Path ordersCsv, Path dir) throws IOException {
        Map<String, Long> exposedRows = new TreeMap<>(jdbc.sql(
                        "SELECT variant, count(*) FROM exposure_log WHERE experiment_id = :id GROUP BY variant")
                .param("id", experimentId).query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2))).list()
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
        Map<String, int[]> byAssigned = new ConcurrentHashMap<>();   // users, errors, deal-seekers, converted
        for (Outcome o : outcomes) {
            int[] c = byAssigned.computeIfAbsent(o.assigned(), k -> new int[4]);
            c[0]++;
            c[1] += o.status() == 200 ? 0 : 1;
            c[2] += o.dealSeeker() ? 1 : 0;
            c[3] += o.converted() ? 1 : 0;
        }
        double dropped = metrics.counter("experiment.exposures", "result", "dropped").count();
        double failed = metrics.counter("experiment.exposures", "result", "failed").count();
        double invalid = metrics.find("experiments.invalid").counters().stream().mapToDouble(c -> c.count()).sum();

        System.out.printf("EXPERIMENT conversion-sim scenario=%s users=%d seed=%d traffic=%d served=%s elapsed_ms=%d "
                        + "transport_errors=%d exposures_dropped=%.0f exposures_failed=%.0f experiments_invalid=%.0f%n",
                scenario, users, seed, traffic, served, elapsedMs, transportErrors, dropped, failed, invalid);
        List<String> summary = new ArrayList<>();
        for (var e : new TreeMap<>(byAssigned).entrySet()) {
            int[] c = e.getValue();
            long exposed = exposedRows.getOrDefault(e.getKey(), 0L);
            System.out.printf("EXPERIMENT conversion-sim   assigned=%s users=%d http_errors=%d deal_seekers=%d "
                    + "converted=%d exposure_rows=%d%n", e.getKey(), c[0], c[1], c[2], c[3], exposed);
            summary.add(String.join(",", Instant.now().toString(), scenario, String.valueOf(users),
                    String.valueOf(seed), String.valueOf(traffic), String.valueOf(served), e.getKey(),
                    String.valueOf(c[0]), String.valueOf(c[1]), String.valueOf(c[2]), String.valueOf(c[3]),
                    String.valueOf(exposed), String.valueOf(elapsedMs)));
        }
        Path csv = dir.resolve("conversion-sim.csv");
        if (!Files.exists(csv)) {
            Files.writeString(csv, "ts,scenario,users,seed,traffic,served,assigned_variant,users_assigned,"
                    + "http_errors,deal_seekers,converted,exposure_rows,elapsed_ms\n");
        }
        Files.write(csv, summary, StandardOpenOption.APPEND);

        String expected = catalog.running().map(Experiment::bucketsPerVariant).orElse(Map.of()).entrySet().stream()
                .map(en -> en.getKey() + "=" + en.getValue()).collect(Collectors.joining(","));
        System.out.printf("EXPERIMENT conversion-sim analyze: python3 analysis/ab_analysis.py --exposures %s "
                        + "--orders %s --experiment %s --expected %s --control control%n",
                exposuresCsv, ordersCsv, experimentId, expected.isEmpty() ? "<not served>" : expected);
    }
}
