package com.platform1.discount.migration.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class BackfillSettingsTest {

    @Test
    void settingsAreValidated() {
        Duration ok = Duration.ofMillis(100);
        assertThatThrownBy(() -> new BackfillJob.Settings(null, 10, 1, ok, 1)).hasMessageContaining("jobId=null");
        assertThatThrownBy(() -> new BackfillJob.Settings(" ", 10, 1, ok, 1)).hasMessageContaining("invalid");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 0, 1, ok, 1)).hasMessageContaining("pageSize=0");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 10, 0, ok, 1)).hasMessageContaining("maxAttempts=0");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 10, 1, Duration.ofMillis(-1), 1)).hasMessageContaining("retryBackoff");
        assertThatThrownBy(() -> new BackfillJob.Settings("j", 10, 1, ok, 0)).hasMessageContaining("invalid");
        assertThat(new BackfillJob.Settings("j", 10, 1, ok, 1).pageSize()).isEqualTo(10);
    }

    @Test
    void theShutdownHookAsksTheJobToStopAndReportsWhetherItFinishedInTime() throws Exception {
        BackfillJob neverRan = new BackfillJob(null, null, null, null, new BackfillJob.Settings("j", 10, 1, Duration.ZERO, 1),
                (p, rows) -> { });
        // The job never runs, so it never finishes: the hook gives up after the grace period and says so.
        assertThat(BackfillCommand.stopGracefully(neverRan, Duration.ofMillis(20))).isFalse();
    }
}
