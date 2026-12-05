package com.platform1.discount.refresh.throttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The AIMD rule on a fake clock: cap 10,000 rows/s, floor 1,000, cut by half above 200 µs/row, +1,000 per window. */
class AdaptiveThrottleTest {

    private static final long SECOND = 1_000_000_000L;

    private final AtomicLong now = new AtomicLong(7 * SECOND);
    private final AtomicLong slept = new AtomicLong();

    private AdaptiveThrottle throttle(boolean adaptive) {
        return throttle(adaptive, 1);
    }

    private AdaptiveThrottle throttle(boolean adaptive, int cutAfterWindows) {
        ThrottleProperties p = new ThrottleProperties(10_000, 1_000, adaptive, 200, 0.5, 1_000, Duration.ofSeconds(1), 500,
                cutAfterWindows);
        return new AdaptiveThrottle(p, new TokenBucket(1, now::get, slept::addAndGet), now::get);
    }

    /** One window of {@code rows} written at {@code microsPerRow}, then the window closes. */
    private void window(AdaptiveThrottle t, int rows, double microsPerRow) {
        now.addAndGet(SECOND);
        t.record(rows, (long) (rows * microsPerRow * 1_000));
    }

    @Test
    void itStartsAtTheCapAndHoldsItWhileTheStoreIsFast() {
        AdaptiveThrottle t = throttle(true);
        assertThat(t.rate()).isEqualTo(10_000);
        for (int i = 0; i < 5; i++) {
            window(t, 5_000, 150);
        }
        assertThat(t.rate()).isEqualTo(10_000);
        assertThat(t.summary()).isEqualTo(new AdaptiveThrottle.Summary(10_000, 10_000, 0, 0));
    }

    @Test
    void aSlowStoreHalvesTheRateDownToTheFloorThenTheRateClimbsBackStepByStep() {
        AdaptiveThrottle t = throttle(true);

        window(t, 5_000, 350);
        assertThat(t.rate()).isEqualTo(5_000);
        window(t, 3_000, 400);
        window(t, 2_000, 250);
        window(t, 1_000, 900);
        assertThat(t.rate()).isEqualTo(1_000);                       // 10,000 -> 5,000 -> 2,500 -> 1,250 -> floor
        window(t, 1_000, 900);
        assertThat(t.rate()).isEqualTo(1_000);                       // never below the floor

        window(t, 1_000, 120);
        assertThat(t.rate()).isEqualTo(2_000);                       // +1,000 per healthy window
        for (int i = 0; i < 20; i++) {
            window(t, 1_000, 120);
        }
        assertThat(t.rate()).isEqualTo(10_000);                      // up to the cap, not beyond
        assertThat(t.summary()).isEqualTo(new AdaptiveThrottle.Summary(10_000, 1_000, 4, 0));
    }

    @Test
    void theLatencyIsPerRowWrittenSoSmallBatchesDoNotDominate() {
        AdaptiveThrottle t = throttle(true);
        t.record(900, 900 * 100_000L);                               // 900 rows at 100 µs
        now.addAndGet(SECOND);
        t.record(100, 100 * 1_000_000L);                             // 100 rows at 1,000 µs closes the window
        // (90 ms + 100 ms) / 1,000 rows = 190 µs per row: healthy. The mean of the two batches (550 µs) would cut.
        assertThat(t.rate()).isEqualTo(10_000);
    }

    @Test
    void aWindowWithTooFewRowsDecidesNothing() {
        AdaptiveThrottle t = throttle(true);
        window(t, 499, 10_000);
        assertThat(t.rate()).isEqualTo(10_000);
        window(t, 500, 10_000);
        assertThat(t.rate()).isEqualTo(5_000);
    }

    @Test
    void oneDecisionPerWindow() {
        AdaptiveThrottle t = throttle(true);
        for (int i = 0; i < 10; i++) {
            t.record(1_000, 1_000 * 900_000L);                       // slow, but the window is still open
            now.addAndGet(SECOND / 20);
        }
        assertThat(t.rate()).isEqualTo(10_000);
        now.addAndGet(SECOND);
        t.record(1_000, 1_000 * 900_000L);
        assertThat(t.rate()).isEqualTo(5_000);
    }

    /** Phase 6: one slow second on a healthy store is not a reason to slow down; a sustained rise is. */
    @Test
    void withCutAfterTwoOnlyTwoSlowWindowsInARowCut() {
        AdaptiveThrottle t = throttle(true, 2);

        window(t, 5_000, 600);
        assertThat(t.rate()).isEqualTo(10_000);                      // one slow window: hold
        window(t, 5_000, 100);
        window(t, 5_000, 600);
        assertThat(t.rate()).isEqualTo(10_000);                      // the healthy window in between reset the run
        window(t, 100, 100);                                         // too few rows: decides nothing, breaks nothing
        window(t, 5_000, 600);
        assertThat(t.rate()).isEqualTo(5_000);                       // two slow windows in a row: cut
        window(t, 5_000, 600);
        assertThat(t.rate()).isEqualTo(5_000);                       // the count starts again after a cut
        window(t, 5_000, 600);
        assertThat(t.rate()).isEqualTo(2_500);

        window(t, 5_000, 600);
        window(t, 5_000, 100);
        assertThat(t.rate()).isEqualTo(3_500);                       // a slow window that cut nothing does not stop
        assertThat(t.summary().decreases()).isEqualTo(2);            // the increase after a healthy one
    }

    @Test
    void notAdaptiveMeansAFixedRate() {
        AdaptiveThrottle t = throttle(false);
        for (int i = 0; i < 12; i++) {
            window(t, 5_000, 5_000);
        }
        assertThat(t.rate()).isEqualTo(10_000);
        assertThat(t.summary().decreases()).isZero();
    }

    @Test
    void waitsAreCountedForTheResultLine() {
        AdaptiveThrottle t = throttle(true);
        assertThat(t.acquire(1_000)).isCloseTo(SECOND / 10, within(1_000L));   // empty bucket: 1,000 rows at 10,000/s
        assertThat(t.acquire(1_000)).isCloseTo(SECOND / 5, within(1_000L));    // queued behind the first
        assertThat(t.summary().waitedNanos()).isCloseTo(3 * SECOND / 10, within(2_000L));
        assertThat(slept.get()).isEqualTo(t.summary().waitedNanos());
    }
}
