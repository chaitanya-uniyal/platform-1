package com.platform1.discount.refresh;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.refresh.calibrate.CalibrateProperties;
import com.platform1.discount.refresh.oldjob.OldJobProperties;
import com.platform1.discount.refresh.process.ProcessProperties;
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
}
