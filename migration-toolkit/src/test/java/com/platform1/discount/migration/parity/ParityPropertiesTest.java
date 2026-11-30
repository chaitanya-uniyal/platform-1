package com.platform1.discount.migration.parity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.entitlement.RowComparison.Difference;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ParityPropertiesTest {

    static final ParityProperties.Sample SAMPLE = new ParityProperties.Sample(100, Duration.ofSeconds(1), 0.5, Duration.ZERO);

    @Test
    void keysPerRoundFollowTheRateAndTheInterval() {
        assertThat(SAMPLE.keysPerRound()).isEqualTo(100);
        assertThat(new ParityProperties.Sample(100, Duration.ofMillis(250), 0.5, Duration.ZERO).keysPerRound()).isEqualTo(25);
        assertThat(new ParityProperties.Sample(0.1, Duration.ofSeconds(1), 0.5, Duration.ZERO).keysPerRound()).isEqualTo(1);
    }

    @Test
    void rejectsSettingsThatCannotWork() {
        assertThatThrownBy(() -> new ParityProperties.Sample(0, Duration.ofSeconds(1), 0.5, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties.Sample(10, Duration.ZERO, 0.5, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties.Sample(10, Duration.ofSeconds(1), 1.5, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties.Sample(10, Duration.ofSeconds(1), 0.5, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties.Sample(Double.POSITIVE_INFINITY, Duration.ofSeconds(1), 0.5, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties.Sample(10, null, 0.5, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties.Sample(10, Duration.ofSeconds(-1), 0.5, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties.Sample(10, Duration.ofSeconds(1), -0.1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties.Sample(10, Duration.ofSeconds(1), 0.5, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties(1, 1, null, 1, 1, SAMPLE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties(0, 1, Duration.ZERO, 1, 1, SAMPLE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties(1, 0, Duration.ZERO, 1, 1, SAMPLE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties(1, 1, Duration.ofSeconds(-1), 1, 1, SAMPLE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties(1, 1, Duration.ZERO, -1, 1, SAMPLE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties(1, 1, Duration.ZERO, 1, 0, SAMPLE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParityProperties(1, 1, Duration.ZERO, 1, 1, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theRecheckQueueIsFirstInFirstDueAndBounded() {
        AtomicLong now = new AtomicLong();
        RecheckQueue q = new RecheckQueue(2, Duration.ofNanos(100), now::get);
        assertThat(q.nanosUntilNextDue()).isEqualTo(-1);
        assertThat(q.offer("a", Difference.MISSING_IN_NEW, true)).isTrue();
        now.set(40);
        assertThat(q.offer("b", Difference.STALE_IN_NEW, false)).isTrue();
        assertThat(q.offer("c", Difference.STALE_IN_NEW, true)).isFalse();              // full
        assertThat(q.nanosUntilNextDue()).isEqualTo(60);
        assertThat(q.takeDue(10)).isEmpty();
        now.set(100);
        assertThat(q.takeDue(10)).extracting(RecheckQueue.Suspect::userId).containsExactly("a");
        now.set(1_000);
        assertThat(q.nanosUntilNextDue()).isZero();
        assertThat(q.takeDue(10)).extracting(RecheckQueue.Suspect::userId).containsExactly("b");
        assertThat(q.size()).isZero();
    }
}
