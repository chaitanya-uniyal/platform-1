package com.platform1.discount.migration.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

class BackfillSettingsTest {

    @Test
    void settingsAreValidated() {
        Duration ok = Duration.ofMillis(100);
        assertThatThrownBy(() -> new BackfillJob.Settings(null, 10, 1, ok, 1, ok)).hasMessageContaining("jobId=null");
        assertThatThrownBy(() -> new BackfillJob.Settings(" ", 10, 1, ok, 1, ok)).hasMessageContaining("invalid");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 0, 1, ok, 1, ok)).hasMessageContaining("pageSize=0");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 10, 0, ok, 1, ok)).hasMessageContaining("maxAttempts=0");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 10, 1, Duration.ofMillis(-1), 1, ok)).hasMessageContaining("retryBackoff");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 10, 1, ok, 0, ok)).hasMessageContaining("invalid");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 10, 1, ok, 1, Duration.ofMillis(-1))).hasMessageContaining("durabilityWindow");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 10, 1, ok, 1, null)).hasMessageContaining("durabilityWindow=null");
        assertThat(new BackfillJob.Settings("j", 10, 1, ok, 1, Duration.ZERO).pageSize()).isEqualTo(10);
    }

    @Test
    void theShutdownHookAsksTheJobToStopAndReportsWhetherItFinishedInTime() throws Exception {
        BackfillJob neverRan = new BackfillJob(null, null, null, null, new BackfillJob.Settings("j", 10, 1, Duration.ZERO, 1, Duration.ZERO),
                (p, rows) -> { });
        // The job never runs, so it never finishes: the hook gives up after the grace period and says so.
        assertThat(BackfillCommand.stopGracefully(neverRan, new CountDownLatch(1), Duration.ofMillis(20))).isFalse();
    }

    @Test
    void theShutdownHookAlsoWaitsForTheResultLineAfterTheJobReturned() throws Exception {
        BackfillJob stops = new BackfillJob(null, null, null, null, new BackfillJob.Settings("j", 10, 1, Duration.ZERO, 1, Duration.ZERO),
                (p, rows) -> { });
        try {
            stops.run("r");                           // no checkpoint store: fails at once, but counts "finished" down
        } catch (RuntimeException expected) {
            // the job is finished either way
        }
        CountDownLatch reported = new CountDownLatch(1);
        assertThat(BackfillCommand.stopGracefully(stops, reported, Duration.ofMillis(20))).isFalse();   // not reported yet
        reported.countDown();
        assertThat(BackfillCommand.stopGracefully(stops, reported, Duration.ofMillis(20))).isTrue();
    }
}
