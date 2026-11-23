package com.platform1.discount.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class TtlTest {

    @Test
    void staysWithinTheJitterBand() {
        Random random = new Random(42);
        Duration base = Duration.ofMinutes(10);
        for (int i = 0; i < 10_000; i++) {
            long ms = Ttl.jittered(base, 0.2, random).toMillis();
            assertThat(ms).isBetween(480_000L, 720_000L);
        }
    }

    @Test
    void actuallySpreadsExpiry() {
        Random random = new Random(7);
        Set<Long> distinct = IntStream.range(0, 1_000)
                .mapToObj(i -> Ttl.jittered(Duration.ofMinutes(10), 0.2, random).toSeconds())
                .collect(Collectors.toSet());
        assertThat(distinct.size()).isGreaterThan(100); // identical TTLs would give 1
    }

    @Test
    void zeroJitterIsExact() {
        assertThat(Ttl.jittered(Duration.ofSeconds(30), 0, new Random(1))).isEqualTo(Duration.ofSeconds(30));
    }
}
