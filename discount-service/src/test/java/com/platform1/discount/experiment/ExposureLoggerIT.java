package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfig.class)
class ExposureLoggerIT {

    private static final Instant T0 = Instant.parse("2026-11-24T10:00:00Z");

    @Autowired JdbcClient jdbc;
    @Autowired ExperimentCatalog catalog;
    @Autowired ExposureLogger exposures;
    @Autowired ExposureRepository repository;
    @Autowired javax.sql.DataSource dataSource;
    Experiments experiments;

    @BeforeEach
    void setUp() {
        experiments = new Experiments(jdbc, catalog, exposures);
        experiments.deleteAll();
        experiments.insert("exp-log", Experiments.FIRST_ORDER_25, 100, "STOPPED");
    }

    @AfterEach
    void tearDown() {
        experiments.deleteAll();
    }

    /** A separate logger = a separate JVM: its in-memory dedupe knows nothing about the others. */
    private ExposureLogger newInstance(SimpleMeterRegistry metrics) {
        return new ExposureLogger(repository, metrics, new ExperimentProperties(Duration.ofSeconds(30), null));
    }

    private long rows(String where) {
        return jdbc.sql("SELECT count(*) FROM exposure_log WHERE " + where).query(Long.class).single();
    }

    @Test
    void fourInstancesExposingTheSameUserAtOnceWriteOneRowAndTheFirstWriteWins() throws Exception {
        List<SimpleMeterRegistry> registries = new ArrayList<>();
        List<ExposureLogger> instances = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            registries.add(new SimpleMeterRegistry());
            instances.add(newInstance(registries.get(i)));
            instances.get(i).record(new Exposure("u-shared", "exp-log", "control", T0.plusSeconds(i)));
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> flushes = new ArrayList<>();
        for (ExposureLogger instance : instances) {
            flushes.add(pool.submit(() -> {
                go.await();
                instance.flush();
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : flushes) {
            f.get();
        }
        pool.shutdown();

        assertThat(rows("user_id = 'u-shared'")).isEqualTo(1);
        double logged = registries.stream().mapToDouble(r -> r.counter("experiment.exposures", "result", "logged").count()).sum();
        double already = registries.stream().mapToDouble(r -> r.counter("experiment.exposures", "result", "already_logged").count()).sum();
        assertThat(logged).isEqualTo(1);
        assertThat(already).isEqualTo(3);
    }

    @Test
    void thirtyTwoThreadsRecordingRepeatViewsOfAThousandUsersWriteExactlyAThousandRows() throws Exception {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        ExposureLogger logger = newInstance(metrics);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> tasks = new ArrayList<>();
        for (int t = 0; t < 32; t++) {
            tasks.add(pool.submit(() -> {
                go.await();
                for (int view = 0; view < 5; view++) {
                    for (int u = 0; u < 1000; u++) {
                        logger.record(new Exposure("u" + u, "exp-log", "treatment", T0));
                    }
                    logger.flush();   // flushes race with records on other threads
                }
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : tasks) {
            f.get();
        }
        pool.shutdown();
        logger.flush();

        assertThat(rows("experiment_id = 'exp-log'")).isEqualTo(1000);
        assertThat(metrics.counter("experiment.exposures", "result", "logged").count()).isEqualTo(1000);
        assertThat(metrics.counter("experiment.exposures", "result", "duplicate").count()).isEqualTo(32 * 5 * 1000 - 1000);
    }

    @Test
    void anExposureForADeletedExperimentDoesNotLoseTheRestOfTheBatch() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        ExposureLogger logger = newInstance(metrics);
        logger.record(new Exposure("u1", "exp-log", "control", T0));
        logger.record(new Exposure("u2", "no-such-experiment", "control", T0));   // foreign key violation
        logger.record(new Exposure("u3", "exp-log", "control", T0));
        logger.flush();
        assertThat(rows("experiment_id = 'exp-log'")).isEqualTo(2);
        assertThat(metrics.counter("experiment.exposures", "result", "failed").count()).isEqualTo(1);
    }

    @Test
    void aStuckInsertTimesOutAndIsRetriedLaterWithItsOriginalTimestamp() {
        // A trigger that sleeps 10 s for one user stands in for a locked or overloaded database.
        jdbc.sql("""
                CREATE OR REPLACE FUNCTION test_slow_exposure() RETURNS trigger AS $$
                BEGIN IF NEW.user_id = 'u-slow' THEN PERFORM pg_sleep(10); END IF; RETURN NEW; END $$
                LANGUAGE plpgsql""").update();
        jdbc.sql("CREATE TRIGGER test_slow_exposure BEFORE INSERT ON exposure_log "
                + "FOR EACH ROW EXECUTE FUNCTION test_slow_exposure()").update();
        try {
            SimpleMeterRegistry metrics = new SimpleMeterRegistry();
            ExposureLogger logger = new ExposureLogger(new ExposureRepository(dataSource, 1), metrics,
                    new ExperimentProperties(Duration.ofSeconds(30), null));
            logger.record(new Exposure("u-slow", "exp-log", "control", T0));

            long started = System.nanoTime();
            logger.flush();
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            assertThat(elapsedMs).isBetween(900L, 4_000L);   // the 1 s statement timeout, not the 10 s sleep
            assertThat(metrics.counter("experiment.exposures", "result", "retried").count()).isEqualTo(1);
            assertThat(rows("user_id = 'u-slow'")).isZero();

            jdbc.sql("DROP TRIGGER test_slow_exposure ON exposure_log").update();   // the database recovers
            logger.flush();
            assertThat(rows("user_id = 'u-slow'")).isEqualTo(1);
            Instant ts = jdbc.sql("SELECT ts FROM exposure_log WHERE user_id = 'u-slow'")
                    .query(java.time.OffsetDateTime.class).single().toInstant();
            assertThat(ts).isEqualTo(T0);
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS test_slow_exposure ON exposure_log").update();
            jdbc.sql("DROP FUNCTION IF EXISTS test_slow_exposure()").update();
        }
    }

    @Test
    void theDatasourceHasASocketTimeoutBackstop() {
        var hikari = (com.zaxxer.hikari.HikariDataSource) dataSource;
        assertThat(hikari.getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("30");
    }

    @Test
    void storesTheAssignmentTimeNotTheWriteTime() {
        ExposureLogger logger = newInstance(new SimpleMeterRegistry());
        logger.record(new Exposure("u-ts", "exp-log", "control", T0));
        logger.flush();
        Instant ts = jdbc.sql("SELECT ts FROM exposure_log WHERE user_id = 'u-ts'")
                .query(java.time.OffsetDateTime.class).single().toInstant();
        assertThat(ts).isEqualTo(T0);
    }
}
