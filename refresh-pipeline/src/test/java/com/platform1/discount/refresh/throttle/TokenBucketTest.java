package com.platform1.discount.refresh.throttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TokenBucketTest {

    /** Waits are computed in floating point: equal to the nanosecond is not the claim, to the microsecond is. */
    private static final org.assertj.core.data.Offset<Long> NS = within(1_000L);

    /** A clock that moves only when the test moves it; sleeps are recorded, not taken. */
    static final class FakeTime {
        final AtomicLong now = new AtomicLong(5_000_000_000L);
        final List<Long> sleeps = new ArrayList<>();

        TokenBucket bucket(double perSecond) {
            return new TokenBucket(perSecond, now::get, sleeps::add);
        }

        void advance(long nanos) {
            now.addAndGet(nanos);
        }
    }

    @Test
    void theBucketStartsEmptyAndALargeBatchGoesIntoDebt() {
        FakeTime t = new FakeTime();
        TokenBucket bucket = t.bucket(10_000);

        assertThat(bucket.acquire(1_000)).isCloseTo(100_000_000L, NS);   // 1,000 rows at 10,000/s: 0.1 s
        assertThat(t.sleeps).singleElement().satisfies(n -> assertThat(n).isCloseTo(100_000_000L, NS));
    }

    @Test
    void callersQueueBehindEachOthersDebt() {
        FakeTime t = new FakeTime();
        TokenBucket bucket = t.bucket(1_000);

        // Three workers ask at the same instant: each waits for its own place, the debt of the earlier ones included.
        assertThat(bucket.reserve(500)).isCloseTo(500_000_000L, NS);
        assertThat(bucket.reserve(500)).isCloseTo(1_000_000_000L, NS);
        assertThat(bucket.reserve(1_000)).isCloseTo(2_000_000_000L, NS);
        t.advance(2_000_000_000L);                                   // the debt is repaid
        assertThat(bucket.reserve(1)).isCloseTo(1_000_000L, NS);         // and nothing was earned beyond it
    }

    @Test
    void idleTimeIsCreditedUpToOneSecondOfTheRate() {
        FakeTime t = new FakeTime();
        TokenBucket bucket = t.bucket(1_000);

        t.advance(60_000_000_000L);                                  // a minute without writes
        assertThat(bucket.reserve(1_000)).isZero();                  // one second's worth was saved up
        assertThat(bucket.reserve(1_000)).isCloseTo(1_000_000_000L, NS); // not more
    }

    @Test
    void theLongRunRateIsExact() {
        FakeTime t = new FakeTime();
        TokenBucket bucket = t.bucket(20_000);
        long slept = 0;
        for (int i = 0; i < 200; i++) {                              // 200 batches of 1,000 rows = 200,000 rows
            long wait = bucket.reserve(1_000);
            t.advance(wait);                                         // the caller sleeps for it
            slept += wait;
        }
        assertThat(slept).isBetween(9_999_000_000L, 10_001_000_000L);   // 200,000 rows at 20,000/s: 10 s
    }

    @Test
    void aRateChangeRepaysTheDebtAtTheNewRate() {
        FakeTime t = new FakeTime();
        TokenBucket bucket = t.bucket(10_000);

        bucket.reserve(10_000);                                      // 1 s of debt at 10,000/s
        t.advance(500_000_000L);                                     // half of it repaid at the old rate
        bucket.setRate(1_000);                                       // cut to a tenth
        assertThat(bucket.rate()).isCloseTo(1_000.0, within(1e-6));
        assertThat(bucket.reserve(1)).isCloseTo(5_001_000_000L, NS);     // 5,000 rows of debt left, at 1,000/s

        t.advance(60_000_000_000L);
        assertThat(bucket.reserve(1_000)).isZero();                  // the credit is capped at the NEW rate's second
        assertThat(bucket.reserve(1)).isCloseTo(1_000_000L, NS);
    }

    @Test
    void rejectsNonsense() {
        assertThatThrownBy(() -> new TokenBucket(0)).hasMessageContaining("rate");
        assertThatThrownBy(() -> new TokenBucket(Double.NaN)).hasMessageContaining("rate");
        assertThatThrownBy(() -> new TokenBucket(Double.POSITIVE_INFINITY)).hasMessageContaining("rate");
        assertThatThrownBy(() -> new TokenBucket(10).setRate(-1)).hasMessageContaining("rate");
        assertThatThrownBy(() -> new FakeTime().bucket(10).acquire(0)).hasMessageContaining("permits");
    }

    /**
     * Real threads, real time: 8 workers sharing one bucket together get the rate, not 8 times it, and wait in
     * parallel (the total is the work's time, not the sum of everyone's waits).
     */
    @Test
    void eightThreadsShareTheRate() throws Exception {
        TokenBucket bucket = new TokenBucket(20_000);                // starts empty
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Long>> waits = new ArrayList<>();
        for (int w = 0; w < 8; w++) {
            waits.add(pool.submit(() -> {
                start.await();
                long waited = 0;
                for (int i = 0; i < 5; i++) {
                    waited += bucket.acquire(500);                   // 8 x 5 x 500 = 20,000 rows
                }
                return waited;
            }));
        }
        long t0 = System.nanoTime();
        start.countDown();
        long totalWaited = 0;
        for (Future<Long> f : waits) {
            totalWaited += f.get();
        }
        long elapsed = System.nanoTime() - t0;
        pool.shutdown();

        assertThat(elapsed).isBetween(950_000_000L, 3_000_000_000L);  // 20,000 rows at 20,000/s from empty: 1 s
        assertThat(totalWaited).isGreaterThan(2 * elapsed);           // the waits overlapped
    }

    @Test
    void anInterruptEndsTheWaitEarlyAndStaysSet() {
        Thread.currentThread().interrupt();
        long t0 = System.nanoTime();
        TokenBucket.sleep(5_000_000_000L);
        assertThat(System.nanoTime() - t0).isLessThan(1_000_000_000L);
        assertThat(Thread.interrupted()).isTrue();                    // also clears it for the next test
    }
}
