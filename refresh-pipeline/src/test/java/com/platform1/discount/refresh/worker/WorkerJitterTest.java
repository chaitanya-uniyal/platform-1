package com.platform1.discount.refresh.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Sweep after I3a (row 46): idle polls are spread over [0.5, 1.5) of the interval, so idle workers drift apart. */
class WorkerJitterTest {

    @Test
    void pollsAreSpreadAroundTheInterval() {
        long[] waits = IntStream.range(0, 2_000).mapToLong(i -> Worker.jittered(Duration.ofMillis(500))).toArray();
        assertThat(Arrays.stream(waits).boxed().toList()).allSatisfy(w -> assertThat(w).isBetween(250L, 749L));
        assertThat(Arrays.stream(waits).distinct().count()).isGreaterThan(100);
        assertThat(Worker.jittered(Duration.ZERO)).isZero();
        assertThat(Worker.jittered(Duration.ofMillis(1))).isEqualTo(1);
    }
}
