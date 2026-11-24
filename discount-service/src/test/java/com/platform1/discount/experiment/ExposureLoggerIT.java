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
    @Autowired ExposureRepository repository;
    Experiments experiments;

    @BeforeEach
    void setUp() {
        experiments = new Experiments(jdbc, catalog);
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
    void storesTheAssignmentTimeNotTheWriteTime() {
        ExposureLogger logger = newInstance(new SimpleMeterRegistry());
        logger.record(new Exposure("u-ts", "exp-log", "control", T0));
        logger.flush();
        Instant ts = jdbc.sql("SELECT ts FROM exposure_log WHERE user_id = 'u-ts'")
                .query(java.time.OffsetDateTime.class).single().toInstant();
        assertThat(ts).isEqualTo(T0);
    }
}
