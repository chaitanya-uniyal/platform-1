package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;

class ExposureLoggerTest {

    private static final Instant T = Instant.parse("2026-11-24T10:00:00Z");

    private final List<List<Exposure>> written = new ArrayList<>();
    private final ExposureRepository repo = mock(ExposureRepository.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private ExposureLogger logger(int capacity, int batch) {
        when(repo.insertIgnoringDuplicates(anyList())).thenAnswer(inv -> {
            List<Exposure> rows = List.copyOf(inv.getArgument(0));
            written.add(rows);
            return rows.size();
        });
        return new ExposureLogger(repo, metrics, new ExperimentProperties(Duration.ofSeconds(30),
                new ExperimentProperties.Exposure(capacity, batch, null, 0, null, null)));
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
        logger.record(exposure("u1"));
        logger.record(exposure("u1"));
        logger.record(new Exposure("u1", "other-exp", "control", T));   // a different experiment is a new pair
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
        logger.record(exposure("u3"));               // queue full
        assertThat(count("dropped")).isEqualTo(1);
        logger.flush();
        logger.record(exposure("u3"));               // retried on the user's next request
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
    void aFailedWriteForgetsThePairsSoTheNextRequestRecordsThemAgain() {
        ExposureLogger logger = logger(10, 10);
        when(repo.insertIgnoringDuplicates(anyList()))
                .thenThrow(new DataAccessResourceFailureException("db down"))
                .thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        logger.record(exposure("u1"));
        logger.flush();
        assertThat(count("failed")).isEqualTo(1);

        logger.record(exposure("u1"));               // not a "duplicate": the failed pair was forgotten
        assertThat(count("duplicate")).isZero();
        logger.flush();
        assertThat(count("logged")).isEqualTo(1);
    }

    @Test
    void aDataErrorIsIsolatedToItsRow() {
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
    void nothingIsWrittenWhenNothingWasRecorded() {
        logger(10, 10).flush();
        verify(repo, never()).insertIgnoringDuplicates(anyList());
    }
}
