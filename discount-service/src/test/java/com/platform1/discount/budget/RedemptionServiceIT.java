package com.platform1.discount.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Idempotency and end-to-end budget guarantees, run against BOTH ledgers. */
@SpringBootTest
@Import(TestcontainersConfig.class)
class RedemptionServiceIT {

    @Autowired SqlBudgetLedger sql;
    @Autowired RedisBudgetLedger redis;
    @Autowired RedemptionRepository repo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcClient jdbc;
    Campaigns campaigns;

    @BeforeEach
    void setUp() {
        campaigns = new Campaigns(jdbc);
    }

    private BudgetLedger ledger(String name) {
        return name.equals("sql") ? sql : redis;
    }

    private RedemptionService service(String ledger) {
        return new RedemptionService(ledger(ledger), repo, tx, new SimpleMeterRegistry());
    }

    private static RedeemCommand cmd(String key, String user, String campaign, String amount) {
        return new RedeemCommand(key, user, campaign, new BigDecimal(amount));
    }

    private long rows(String campaign) {
        return jdbc.sql("SELECT count(*) FROM redemptions WHERE campaign_id = :c").param("c", campaign)
                .query(Long.class).single();
    }

    private static String key() {
        return "key-" + UUID.randomUUID();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "redis"})
    void retryWithTheSameKeyReturnsTheOriginalAndSpendsOnce(String ledger) {
        String c = campaigns.create("10.00", "10.00");
        String k = key();
        var first = service(ledger).redeem(cmd(k, "u1", c, "2.50"));
        var retry = service(ledger).redeem(cmd(k, "u1", c, "2.50"));

        assertThat(first).isInstanceOf(RedemptionOutcome.Created.class);
        assertThat(retry).isInstanceOf(RedemptionOutcome.Replayed.class);
        assertThat(((RedemptionOutcome.Replayed) retry).redemption().redemptionId())
                .isEqualTo(((RedemptionOutcome.Created) first).redemption().redemptionId());
        assertThat(rows(c)).isEqualTo(1);
        assertThat(ledger(ledger).remaining(c)).isEqualByComparingTo("7.50");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "redis"})
    void sameKeyWithADifferentPayloadIsAConflictAndSpendsNothing(String ledger) {
        String c = campaigns.create("10.00", "10.00");
        String k = key();
        service(ledger).redeem(cmd(k, "u1", c, "2.00"));
        var reused = service(ledger).redeem(cmd(k, "u1", c, "3.00"));

        assertThat(reused).isInstanceOf(RedemptionOutcome.KeyConflict.class);
        assertThat(rows(c)).isEqualTo(1);
        assertThat(ledger(ledger).remaining(c)).isEqualByComparingTo("8.00");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "redis"})
    void concurrentRetriesWithOneKeySpendExactlyOnce(String ledger) throws Exception {
        String c = campaigns.create("10.00", "10.00");
        String k = key();
        RedemptionService svc = service(ledger);
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<RedemptionOutcome>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return svc.redeem(cmd(k, "u1", c, "1.00"));
            }));
        }
        start.countDown();
        List<RedemptionOutcome> outcomes = new ArrayList<>();
        for (var f : futures) {
            outcomes.add(f.get());
        }
        pool.shutdown();

        assertThat(outcomes).filteredOn(o -> o instanceof RedemptionOutcome.Created).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof RedemptionOutcome.Replayed).hasSize(threads - 1);
        assertThat(rows(c)).isEqualTo(1);
        assertThat(ledger(ledger).remaining(c)).isEqualByComparingTo("9.00"); // losers' spends were undone/released
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "redis"})
    void rejectionIsNotStoredSoARetryIsEvaluatedAgain(String ledger) {
        String c = campaigns.create("1.00", "10.00");
        String k = key();
        var rejected = service(ledger).redeem(cmd(k, "u1", c, "2.00"));
        assertThat(rejected).isEqualTo(new RedemptionOutcome.Rejected(RejectionReason.INSUFFICIENT_BUDGET));
        assertThat(rows(c)).isZero();
        assertThat(repo.findByIdempotencyKey(k)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "redis"})
    void failureAfterTheReservationGivesTheBudgetBack(String ledger) {
        String c = campaigns.create("10.00", "10.00");
        RedemptionRepository failing = new RedemptionRepository(jdbc) {
            @Override
            public Redemption insert(RedeemCommand cmd) {
                throw new DataAccessResourceFailureException("simulated: database connection lost after reserve");
            }
        };
        var svc = new RedemptionService(ledger(ledger), failing, tx, new SimpleMeterRegistry());
        ledger(ledger).reserve(c, "warm", new BigDecimal("1.00"));  // loads Redis state; remaining 9.00 for both

        assertThatThrownBy(() -> svc.redeem(cmd(key(), "u1", c, "4.00")))
                .isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(ledger(ledger).remaining(c)).isEqualByComparingTo("9.00"); // SQL: rolled back; Redis: released
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "redis"})
    void distinctKeysRacingForTheLastUnitsRecordExactlyTheBudget(String ledger) throws Exception {
        String c = campaigns.create("10.00", "10.00");
        RedemptionService svc = service(ledger);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<RedemptionOutcome>> futures = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            int n = i;
            futures.add(pool.submit(() -> {
                start.await();
                return svc.redeem(cmd(key(), "user-" + n, c, "1.00"));
            }));
        }
        start.countDown();
        int created = 0, rejected = 0;
        for (var f : futures) {
            var o = f.get();
            if (o instanceof RedemptionOutcome.Created) created++;
            if (o instanceof RedemptionOutcome.Rejected) rejected++;
        }
        pool.shutdown();

        assertThat(created).isEqualTo(10);
        assertThat(rejected).isEqualTo(90);
        assertThat(rows(c)).isEqualTo(10);
        BigDecimal recorded = jdbc.sql("SELECT SUM(amount) FROM redemptions WHERE campaign_id = :c").param("c", c)
                .query(BigDecimal.class).single();
        assertThat(recorded).isEqualByComparingTo("10.00");
    }
}
