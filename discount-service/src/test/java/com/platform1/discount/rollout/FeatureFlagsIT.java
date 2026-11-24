package com.platform1.discount.rollout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.support.TestcontainersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfig.class)
class FeatureFlagsIT {

    @Autowired JdbcClient jdbc;
    @Autowired FeatureFlags flags;

    @AfterEach
    void restore() {
        new Flags(jdbc, flags).reset();
    }

    @Test
    void theMigrationSeedsTheReadPathAtFullRollout() {
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH)).isEqualTo(new FlagState(100, false));
    }

    @Test
    void anUpdatedRowIsServedAfterInvalidate() {
        new Flags(jdbc, flags).set(Flag.PRECOMPUTED_READ_PATH, 25, true);
        assertThat(flags.state(Flag.PRECOMPUTED_READ_PATH)).isEqualTo(new FlagState(25, true));
    }

    @Test
    void theDatabaseRejectsAnImpossiblePercentage() {
        assertThatThrownBy(() -> jdbc.sql("UPDATE feature_flags SET rollout_pct = 150").update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
