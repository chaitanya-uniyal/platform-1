package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ExperimentPropertiesTest {

    @Test
    void missingSettingsTakeDefaults() {
        ExperimentProperties.Exposure e = new ExperimentProperties(null, null).exposure();
        assertThat(e.queueCapacity()).isEqualTo(10_000);
        assertThat(e.batchSize()).isEqualTo(500);
        assertThat(e.maxAttempts()).isEqualTo(5);
        assertThat(e.writeTimeout()).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void anExplicitZeroIsRejectedNotSilentlyReplacedByTheDefault() {
        assertThatThrownBy(() -> new ExperimentProperties.Exposure(0, null, null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExperimentProperties.Exposure(null, null, null, null, null, null, 0, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExperimentProperties.Exposure(null, null, null, null, null,
                Duration.ofMillis(500), null, null)).hasMessageContaining("write-timeout");   // JDBC timeouts are whole seconds
    }
}
