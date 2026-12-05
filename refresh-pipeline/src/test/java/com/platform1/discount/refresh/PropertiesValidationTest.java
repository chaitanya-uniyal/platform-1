package com.platform1.discount.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.refresh.calibrate.CalibrateProperties;
import com.platform1.discount.refresh.oldjob.OldJobProperties;
import com.platform1.discount.refresh.process.ProcessProperties;
import com.platform1.discount.refresh.throttle.ThrottleProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** A wrong setting stops the command at start-up, before any data is read or written. */
class PropertiesValidationTest {

    @Test
    void processingNeedsPositiveBatchAndFetchSizes() {
        assertThatCode(() -> new ProcessProperties(1, 1)).doesNotThrowAnyException();
        assertThatThrownBy(() -> new ProcessProperties(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProcessProperties(1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theOldJobNeedsPositiveSizes() {
        assertThatCode(() -> new OldJobProperties(1, 1, 1)).doesNotThrowAnyException();
        assertThatThrownBy(() -> new OldJobProperties(0, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OldJobProperties(1, 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OldJobProperties(1, 1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void calibrationNeedsEnoughSamplesToFitThreeCoefficients() {
        assertThatCode(() -> new CalibrateProperties(1000, 48, 4, 3)).doesNotThrowAnyException();
        assertThatCode(() -> new CalibrateProperties(3, 3, 0, 0)).doesNotThrowAnyException();
        assertThatThrownBy(() -> new CalibrateProperties(2, 2, 1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CalibrateProperties(10, 0, 3, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CalibrateProperties(10, 2, -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CalibrateProperties(10, 2, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CalibrateProperties(10, 3, 0, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CalibrateProperties(10, 11, 0, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theThrottleNeedsAFloorBelowTheCapAndASaneControlLoop() {
        Duration second = Duration.ofSeconds(1);
        assertThatCode(() -> new ThrottleProperties(1, 1, true, 0.1, 0.01, 1, Duration.ofMillis(1), 1, 1))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> new ThrottleProperties(10, 0, true, 200, 0.5, 1, second, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ThrottleProperties(10, 11, true, 200, 0.5, 1, second, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        for (double target : new double[] {0, -1, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatThrownBy(() -> new ThrottleProperties(10, 1, true, target, 0.5, 1, second, 1, 1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (double factor : new double[] {0, 1, 1.5, Double.NaN}) {
            assertThatThrownBy(() -> new ThrottleProperties(10, 1, true, 200, factor, 1, second, 1, 1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new ThrottleProperties(10, 1, true, 200, 0.5, 0, second, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ThrottleProperties(10, 1, true, 200, 0.5, 1, second, 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ThrottleProperties(10, 1, true, 200, 0.5, 1, second, 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        for (Duration every : new Duration[] {null, Duration.ZERO, Duration.ofSeconds(-1)}) {
            assertThatThrownBy(() -> new ThrottleProperties(10, 1, true, 200, 0.5, 1, every, 1, 1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(new ThrottleProperties(10, 2, true, 200, 0.5, 1, second, 1, 1).lowestRowsPerSecond()).isEqualTo(2);
        assertThat(new ThrottleProperties(10, 2, false, 200, 0.5, 1, second, 1, 1).lowestRowsPerSecond()).isEqualTo(10);
    }
}
