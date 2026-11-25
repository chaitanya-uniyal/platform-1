package com.platform1.discount.rollout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class FeatureFlagsTest {

    private final FeatureFlagRepository repo = mock(FeatureFlagRepository.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final AtomicLong nanos = new AtomicLong();
    private final List<Runnable> queued = new ArrayList<>();
    private final FeatureFlags flags = new FeatureFlags(repo, metrics,
            new RolloutProperties(Duration.ofSeconds(5), null, null), nanos::get, queued::add);
    private final ReadPathRouter router = new ReadPathRouter(flags);

    /** Running a refresh can enqueue follow-up maintenance work, so drain a copy until the queue is empty. */
    private void runBackgroundTasks() {
        while (!queued.isEmpty()) {
            List<Runnable> batch = new ArrayList<>(queued);
            queued.clear();
            batch.forEach(Runnable::run);
        }
    }

    private static Map<String, FlagState> row(int pct, boolean shadow) {
        return Map.of(Flag.PRECOMPUTED_READ_PATH.key(), new FlagState(pct, shadow));
    }

    @Test
    void routesByTheStoredState() {
        when(repo.findAll()).thenReturn(row(0, true));
        assertThat(router.route("anyone")).isEqualTo(ReadPathRouter.Route.LEGACY_WITH_SHADOW);
        flags.invalidate();
        when(repo.findAll()).thenReturn(row(0, false));
        assertThat(router.route("anyone")).isEqualTo(ReadPathRouter.Route.LEGACY);
        flags.invalidate();
        when(repo.findAll()).thenReturn(row(100, true));
        assertThat(router.route("anyone")).isEqualTo(ReadPathRouter.Route.PRECOMPUTED);
    }

    @Test
    void aMissingRowUsesTheFallbackWhichIsTheCurrentPath() {
        when(repo.findAll()).thenReturn(Map.of());
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH)).isEqualTo(new FlagState(100, false));
    }

    @Test
    void aChangeIsSeenAfterTheRefreshInterval() {
        when(repo.findAll()).thenReturn(row(100, false)).thenReturn(row(0, false));
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isEqualTo(100);
        nanos.addAndGet(Duration.ofSeconds(4).toNanos());
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isEqualTo(100);   // still fresh
        nanos.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isEqualTo(100);   // stale: refresh queued
        runBackgroundTasks();
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isZero();         // the rollback is visible
    }

    @Test
    void aFailedRefreshKeepsTheLastKnownFlags() {
        when(repo.findAll()).thenReturn(row(30, true))
                .thenThrow(new DataAccessResourceFailureException("db down"));
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isEqualTo(30);
        nanos.addAndGet(Duration.ofSeconds(6).toNanos());
        flags.state(Flag.PRECOMPUTED_READ_PATH);
        runBackgroundTasks();
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH)).isEqualTo(new FlagState(30, true));
        assertThat(metrics.counter("feature.flags.load.failures").count()).isEqualTo(1);
    }

    @Test
    void aFailedFirstLoadUsesTheFallbackAndRetriesOncePerIntervalNotPerRequest() {
        when(repo.findAll()).thenThrow(new DataAccessResourceFailureException("db down")).thenReturn(row(10, false));
        for (int i = 0; i < 100; i++) {
            assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH)).isEqualTo(Flag.PRECOMPUTED_READ_PATH.fallback());
        }
        verify(repo, times(1)).findAll();   // one attempt, not one per request
        nanos.addAndGet(Duration.ofSeconds(6).toNanos());
        flags.state(Flag.PRECOMPUTED_READ_PATH);
        runBackgroundTasks();
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isEqualTo(10);
        assertThat(metrics.counter("feature.flags.load.failures").count()).isEqualTo(1);
    }

    @Test
    void anInvalidateDuringAnOutageKeepsTheLastLoadedFlagsNotTheFallback() {
        when(repo.findAll()).thenReturn(row(0, false)).thenThrow(new DataAccessResourceFailureException("db down"));
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isZero();   // rolled back
        flags.invalidate();
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isZero();   // not the 100% fallback
    }

    @Test
    void anIdleInstanceServesItsFirstRequestWithTheOldFlags() {
        // The kill switch is not a hard 5 s bound: the reload only starts on a read.
        when(repo.findAll()).thenReturn(row(100, false)).thenReturn(row(0, false));
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isEqualTo(100);
        nanos.addAndGet(Duration.ofSeconds(60).toNanos());                                   // no traffic for 60 s
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isEqualTo(100);   // still the old value
        runBackgroundTasks();
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH).rolloutPct()).isZero();
    }

    @Test
    void gaugesShowTheAgeAndTheValuesThisInstanceApplies() {
        when(repo.findAll()).thenReturn(row(25, true)).thenThrow(new DataAccessResourceFailureException("db down"));
        assertThat(metrics.get("feature.flags.age").gauge().value()).isNaN();                // never loaded
        flags.state(Flag.PRECOMPUTED_READ_PATH);
        assertThat(metrics.get("feature.flags.rollout.pct").tag("flag", "precomputed-read-path").gauge().value())
                .isEqualTo(25);
        assertThat(metrics.get("feature.flags.shadow").tag("flag", "precomputed-read-path").gauge().value())
                .isEqualTo(1);
        nanos.addAndGet(Duration.ofSeconds(6).toNanos());
        flags.state(Flag.PRECOMPUTED_READ_PATH);
        runBackgroundTasks();                                                                 // the refresh fails
        nanos.addAndGet(Duration.ofSeconds(10).toNanos());
        assertThat(metrics.get("feature.flags.age").gauge().value()).isEqualTo(16.0);       // stale, and visible
        assertThat(metrics.get("feature.flags.rollout.pct").tag("flag", "precomputed-read-path").gauge().value())
                .isEqualTo(25);
    }
}
