package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;

class ExposureLoggerTest {

    private static final Instant T = Instant.parse("2026-11-24T10:00:00Z");

    private final List<List<Exposure>> written = new ArrayList<>();
    private final ExposureRepository repo = mock(ExposureRepository.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private ExposureLogger logger(int capacity, int batch) {
        return logger(capacity, batch, 5, Duration.ofSeconds(5));
    }

    private ExposureLogger logger(int capacity, int batch, int maxAttempts, Duration shutdownTimeout) {
        when(repo.insertIgnoringDuplicates(anyList())).thenAnswer(inv -> {
            List<Exposure> rows = List.copyOf(inv.getArgument(0));
            written.add(rows);
            return rows.size();
        });
        return new ExposureLogger(repo, metrics, new ExperimentProperties(Duration.ofSeconds(30),
                new ExperimentProperties.Exposure(capacity, batch, null, null, null, null, maxAttempts,
                        shutdownTimeout)));
    }

    private static Exposure exposure(String user) {
        return new Exposure(user, "exp", "control", T);
    }

    private double count(String result) {
        return metrics.counter("experiment.exposures", "result", result).count();
    }

    @Test
    void aRepeatExposureIsSkippedInMemory() {
        ExposureLogger logger = logger(10, 10);
        assertThat(logger.record(exposure("u1"))).isTrue();
        assertThat(logger.record(exposure("u1"))).isFalse();
        assertThat(logger.record(new Exposure("u1", "other-exp", "control", T))).isTrue();   // a different experiment
        logger.flush();
        assertThat(written).hasSize(1);
        assertThat(written.get(0)).extracting(Exposure::experimentId).containsExactly("exp", "other-exp");
        assertThat(count("duplicate")).isEqualTo(1);
        assertThat(count("logged")).isEqualTo(2);
    }

    @Test
    void aFullQueueDropsInsteadOfBlockingAndForgetsThePair() {
        ExposureLogger logger = logger(2, 10);
        logger.record(exposure("u1"));
        logger.record(exposure("u2"));
        assertThat(logger.record(exposure("u3"))).isFalse();   // queue full
        assertThat(count("dropped")).isEqualTo(1);
        logger.flush();
        assertThat(logger.record(exposure("u3"))).isTrue();    // recorded again on the user's next request
        logger.flush();
        assertThat(written).flatExtracting(l -> l).extracting(Exposure::userId).containsExactly("u1", "u2", "u3");
    }

    @Test
    void writesInBatchesOfTheConfiguredSize() {
        ExposureLogger logger = logger(100, 2);
        for (int i = 0; i < 5; i++) {
            logger.record(exposure("u" + i));
        }
        logger.flush();
        assertThat(written).extracting(List::size).containsExactly(2, 2, 1);
    }

    @Test
    void aFailedWriteIsRetriedWithTheOriginalTimestampWithoutWaitingForTheUser() {
        ExposureLogger logger = logger(10, 10);
        // doX().when() form: re-stubbing with when(repo.insert...(anyList())) would CALL the earlier answer once
        // with an empty list and add a bogus entry to `written` (it did, the first time this test ran).
        doThrow(new DataAccessResourceFailureException("db down"))
                .doAnswer(inv -> {
                    written.add(List.copyOf(inv.getArgument(0)));
                    return 1;
                })
                .when(repo).insertIgnoringDuplicates(anyList());
        logger.record(exposure("u1"));
        logger.flush();
        assertThat(count("retried")).isEqualTo(1);
        assertThat(count("failed")).isZero();

        logger.flush();   // the next writer run, no new request from u1
        assertThat(count("logged")).isEqualTo(1);
        assertThat(written.get(0).get(0).ts()).isEqualTo(T);
        assertThat(logger.record(exposure("u1"))).isFalse();   // still known: no second write
    }

    @Test
    void anExposureIsGivenUpAfterMaxAttemptsAndThenForgotten() {
        ExposureLogger logger = logger(10, 10, 3, Duration.ofSeconds(5));
        when(repo.insertIgnoringDuplicates(anyList())).thenThrow(new DataAccessResourceFailureException("db down"));
        logger.record(exposure("u1"));
        for (int run = 0; run < 3; run++) {
            logger.flush();
        }
        assertThat(count("retried")).isEqualTo(2);
        assertThat(count("failed")).isEqualTo(1);
        logger.flush();
        verify(repo, times(3)).insertIgnoringDuplicates(anyList());   // nothing left to retry
        assertThat(logger.record(exposure("u1"))).isTrue();          // a returning user is recorded again
    }

    @Test
    void aConnectionFailureEndsTheRunInsteadOfTryingEveryBatch() {
        ExposureLogger logger = logger(10, 1);
        when(repo.insertIgnoringDuplicates(anyList())).thenThrow(new DataAccessResourceFailureException("db down"));
        logger.record(exposure("u1"));
        logger.record(exposure("u2"));
        logger.record(exposure("u3"));
        logger.flush();
        verify(repo, times(1)).insertIgnoringDuplicates(anyList());
        assertThat(count("retried")).isEqualTo(1);
    }

    @Test
    void aDataErrorIsIsolatedToItsRowAndThatRowIsGivenUp() {
        ExposureLogger logger = logger(10, 10);
        when(repo.insertIgnoringDuplicates(anyList())).thenAnswer(inv -> {
            List<Exposure> rows = inv.getArgument(0);
            if (rows.stream().anyMatch(e -> e.userId().equals("bad"))) {
                throw new DataIntegrityViolationException("fk");
            }
            return rows.size();
        });
        logger.record(exposure("u1"));
        logger.record(exposure("bad"));
        logger.record(exposure("u2"));
        logger.flush();
        assertThat(count("logged")).isEqualTo(2);
        assertThat(count("failed")).isEqualTo(1);
        assertThat(count("retried")).isZero();   // a data error will not fix itself
    }

    @Test
    void conflictsInTheDatabaseAreCountedAsAlreadyLogged() {
        ExposureLogger logger = logger(10, 10);
        when(repo.insertIgnoringDuplicates(anyList())).thenReturn(1);   // 2 rows sent, 1 already existed
        logger.record(exposure("u1"));
        logger.record(exposure("u2"));
        logger.flush();
        assertThat(count("logged")).isEqualTo(1);
        assertThat(count("already_logged")).isEqualTo(1);
    }

    @Test
    void stopFlushesWhatIsStillQueued() {
        ExposureLogger logger = logger(10, 10);
        logger.start();
        logger.record(exposure("u1"));
        logger.stop();
        assertThat(logger.isRunning()).isFalse();
        assertThat(written).flatExtracting(l -> l).extracting(Exposure::userId).containsExactly("u1");
    }

    @Test
    void stopReturnsWithinItsDeadlineEvenIfAWriteNeverReturns() throws Exception {
        ExposureLogger logger = logger(10, 10, 5, Duration.ofMillis(500));
        CountDownLatch inWrite = new CountDownLatch(1);
        AtomicBoolean release = new AtomicBoolean();
        when(repo.insertIgnoringDuplicates(anyList())).thenAnswer(inv -> {
            inWrite.countDown();
            while (!release.get()) {
                Thread.onSpinWait();   // ignores interrupts, like a socket read in the JDBC driver
            }
            return 1;
        });
        logger.start();
        logger.record(exposure("u1"));
        assertThat(inWrite.await(5, TimeUnit.SECONDS)).isTrue();
        logger.record(exposure("u2"));   // queued behind the stuck write

        long started = System.nanoTime();
        logger.stop();
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        release.set(true);
        assertThat(elapsedMs).isBetween(400L, 1_500L);
    }

    @Test
    void nothingIsWrittenWhenNothingWasRecorded() {
        logger(10, 10).flush();
        verify(repo, never()).insertIgnoringDuplicates(anyList());
    }
}
