package com.platform1.discount.migration.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

    /** A fake clock that advances only when the limiter sleeps (or when the test moves it). */
    static final class FakeTime {
        final AtomicLong now = new AtomicLong(1_000_000_000L);
        final AtomicLong slept = new AtomicLong();

        RateLimiter limiter(double perSecond) {
            return new RateLimiter(perSecond, now::get, nanos -> {
                slept.addAndGet(nanos);
                now.addAndGet(nanos);
            });
        }
    }

    @Test
    void theLongRunRateIsExact() {
        FakeTime t = new FakeTime();
        RateLimiter limiter = t.limiter(10_000);   // 10,000 rows per second

        for (int i = 0; i < 100; i++) {
            limiter.acquire(1_000);                // 100 pages of 1,000 rows = 100,000 rows
        }
        // 100,000 rows at 10,000/s take 10 s; the bucket starts empty, so all of it is waiting.
        assertThat(t.slept.get()).isBetween(9_990_000_000L, 10_000_000_000L);
    }

    @Test
    void timeSpentElsewhereIsCreditedUpToOneSecond() {
        FakeTime t = new FakeTime();
        RateLimiter limiter = t.limiter(1_000);

        t.now.addAndGet(500_000_000L);                // half a second of work (writing the page)
        assertThat(limiter.acquire(500)).isZero();    // 500 tokens were earned meanwhile
        t.now.addAndGet(60_000_000_000L);             // a minute idle: credit is capped at 1 s (1,000 tokens)
        assertThat(limiter.acquire(1_000)).isZero();
        assertThat(limiter.acquire(1_000)).isEqualTo(1_000_000_000L);
    }

    @Test
    void rejectsNonsense() {
        assertThatThrownBy(() -> new RateLimiter(0)).hasMessageContaining("permitsPerSecond");
        assertThatThrownBy(() -> new RateLimiter(Double.NaN)).hasMessageContaining("permitsPerSecond");
        assertThatThrownBy(() -> new RateLimiter(Double.POSITIVE_INFINITY)).hasMessageContaining("permitsPerSecond");
        assertThatThrownBy(() -> new FakeTime().limiter(10).acquire(0)).hasMessageContaining("permits");
    }
}
