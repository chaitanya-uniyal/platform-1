package com.platform1.discount.budget;

import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * EXPERIMENT (not in the default build). Run explicitly:
 *   mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetThroughputExperiment
 * Measures Option A (sql) vs Option B (redis) on ONE hot SYNTHETIC campaign (the worst case for row locks):
 *  - "ledger": reserve() only;
 *  - "service": RedemptionService.redeem(), which in both modes also INSERTs the durable redemption row in PostgreSQL.
 * For each (mode, ledger, threads): 1 warm-up run (discarded), then 5 measured runs of 3000 operations.
 * After every run it checks conservation of money: accepted × 1.00 == budget_total − remaining (and, in service mode,
 * == SUM(redemptions)). Output: "EXPERIMENT budget-throughput ..." lines + target/experiments/budget-throughput.csv.
 * Caveats: Testcontainers on Docker Desktop (VM networking); Hikari pool max 10; Lettuce shares one connection.
 */
// exp.pool: the Hikari pool size for this run (default 10, as in application.yml), for poolVersusRowLock.
@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=${exp.pool:10}")
@Import(TestcontainersConfig.class)
class BudgetThroughputExperiment {

    private static final int OPS = 3000, RUNS = 5;
    private static final int[] THREADS = {8, 32};
    private static final BigDecimal AMOUNT = new BigDecimal("1.00");

    @Autowired SqlBudgetLedger sql;
    @Autowired RedisBudgetLedger redis;
    @Autowired RedemptionRepository repo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcClient jdbc;

    interface Op {
        boolean run(String campaignId, int n); // true = accepted
    }

    @Test
    void measure() throws Exception {
        Campaigns campaigns = new Campaigns(jdbc);
        for (String mode : List.of("ledger", "service")) {
            for (BudgetLedger ledger : List.of(sql, redis)) {
                RedemptionService svc = new RedemptionService(ledger, repo, tx, new SimpleMeterRegistry());
                Op op = mode.equals("ledger")
                        ? (c, n) -> { ledger.reserve(c, "u" + n, AMOUNT); return true; }
                        : (c, n) -> svc.redeem(new RedeemCommand(UUID.randomUUID().toString(), "u" + n, c, AMOUNT))
                                instanceof RedemptionOutcome.Created;
                for (int threads : THREADS) {
                    for (int run = 0; run <= RUNS; run++) {      // run 0 = warm-up, not recorded
                        String c = campaigns.create("1000000.00", "1000000.00");
                        Result r = execute(op, c, threads);
                        BigDecimal remaining = ledger.remaining(c);
                        BigDecimal spent = new BigDecimal("1000000.00").subtract(remaining);
                        boolean conserved = spent.compareTo(AMOUNT.multiply(BigDecimal.valueOf(r.accepted))) == 0;
                        if (mode.equals("service")) {
                            BigDecimal recorded = jdbc.sql("SELECT COALESCE(SUM(amount),0) FROM redemptions WHERE campaign_id=:c")
                                    .param("c", c).query(BigDecimal.class).single();
                            conserved &= recorded.compareTo(spent) == 0;
                        }
                        if (run == 0) {
                            continue;
                        }
                        String line = String.join(",", Instant.now().toString(), mode, ledger.name(),
                                String.valueOf(threads), String.valueOf(run), String.valueOf(OPS),
                                String.valueOf(r.accepted), String.valueOf(r.errors),
                                String.valueOf(Math.round(OPS / (r.elapsedNanos / 1e9))),
                                ms(r.p(50)), ms(r.p(95)), ms(r.p(99)), String.valueOf(conserved));
                        System.out.println("EXPERIMENT budget-throughput " + line);
                        append(line);
                    }
                }
            }
        }
    }

    /**
     * Open-issue sweep (#6): is the SQL ledger's ~2,000 ops/s plateau the connection pool or the hot campaign's row
     * lock? SQL ledger only, 32 threads, the spends spread round-robin over 1 or 8 campaigns, with the pool size
     * given by -Dexp.pool (run once with 10, once with 32). If the pool were the limit, 32 connections would raise
     * one campaign's rate; if the row lock is, only spreading over campaigns does.
     * Run: mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true
     *      -Dit.test='BudgetThroughputExperiment#poolVersusRowLock' -Dexp.pool=10   (then 32)
     */
    @Test
    void poolVersusRowLock() throws Exception {
        Campaigns campaigns = new Campaigns(jdbc);
        String pool = System.getProperty("exp.pool", "10");
        for (int spread : new int[] {1, 8}) {
            for (int run = 0; run <= RUNS; run++) {
                List<String> cs = new java.util.ArrayList<>();
                for (int i = 0; i < spread; i++) {
                    cs.add(campaigns.create("1000000.00", "1000000.00"));
                }
                Result r = execute((c, n) -> { sql.reserve(cs.get(n % cs.size()), "u" + n, AMOUNT); return true; }, cs.get(0), 32);
                BigDecimal spent = BigDecimal.ZERO;
                for (String c : cs) {
                    spent = spent.add(new BigDecimal("1000000.00").subtract(sql.remaining(c)));
                }
                if (run == 0) {
                    continue;
                }
                System.out.println("EXPERIMENT pool-vs-rowlock pool=" + pool + " campaigns=" + spread + " threads=32 run=" + run
                        + " ops_per_s=" + Math.round(OPS / (r.elapsedNanos / 1e9)) + " p99_ms=" + ms(r.p(99))
                        + " conserved=" + (spent.compareTo(AMOUNT.multiply(BigDecimal.valueOf(r.accepted))) == 0));
            }
        }
    }

    private record Result(int accepted, int errors, long elapsedNanos, long[] latencies) {
        long p(int pct) {
            long[] sorted = latencies.clone();
            Arrays.sort(sorted);
            return sorted[Math.min(sorted.length - 1, (int) Math.ceil(pct / 100.0 * sorted.length) - 1)];
        }
    }

    private static Result execute(Op op, String campaignId, int threads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger(), errors = new AtomicInteger();
        long[] latencies = new long[OPS];
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < OPS; i++) {
            int n = i;
            futures.add(pool.submit(() -> {
                start.await();
                long t = System.nanoTime();
                try {
                    if (op.run(campaignId, n)) {
                        accepted.incrementAndGet();
                    }
                } catch (BudgetRejectedException e) {
                    // not expected with a 1,000,000.00 budget; counted as not accepted
                } catch (RuntimeException e) {
                    errors.incrementAndGet();
                }
                latencies[n] = System.nanoTime() - t;
                return null;
            }));
        }
        long t0 = System.nanoTime();
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        long elapsed = System.nanoTime() - t0;
        pool.shutdown();
        return new Result(accepted.get(), errors.get(), elapsed, latencies);
    }

    private static String ms(long nanos) {
        return String.format("%.2f", nanos / 1e6);
    }

    private static void append(String line) throws IOException {
        Path out = Path.of("target/experiments/budget-throughput.csv");
        Files.createDirectories(out.getParent());
        if (!Files.exists(out)) {
            Files.writeString(out, "ts,mode,ledger,threads,run,ops,accepted,errors,ops_per_s,p50_ms,p95_ms,p99_ms,conserved\n");
        }
        Files.writeString(out, line + "\n", StandardOpenOption.APPEND);
    }
}
