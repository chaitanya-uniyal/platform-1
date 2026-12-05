package com.platform1.discount.refresh.calibrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import com.platform1.discount.refresh.plan.CostModel;
import com.platform1.discount.refresh.plan.CostModelStore;
import com.platform1.discount.refresh.plan.ShardSpec;
import com.platform1.discount.refresh.plan.UserCostReader;
import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.RangeWork;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The calibrator against the real history and model table, with a RangeWork whose "timing" is an exact formula:
 * the fit must give the formula back. (Real timings are measured on the 5-million-user data, not in a test.)
 */
class CostCalibratorIT {

    private static final SyntheticPopulation POPULATION = TestPopulation.of(3_000, 5L);

    private final DataSource dataSource = TestDatabase.dataSource();
    private final UserCostReader reader = new UserCostReader(dataSource);
    private final CostModelStore store = new CostModelStore(dataSource);

    @BeforeEach
    void seeded() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION);
    }

    @Test
    void recoversTheCostFormulaFromSampledRangesAndStoresIt() {
        List<String[]> processed = new ArrayList<>();
        RangeWork exact = (start, resumeAfter, end, guard) -> {
            processed.add(new String[] {start, end});
            long[] uo = count(start, end);
            long micros = 800 + 25 * uo[0] + 3 * uo[1];
            return new RangeResult(uo[0], uo[1], uo[0], 0, 0, micros * 1_000);
        };

        CostCalibrator.Calibration c = new CostCalibrator(reader, exact, store)
                .calibrate(new CalibrateProperties(100, 10, 2, 2));

        assertThat(c.fit().b0()).isCloseTo(800, within(1e-6));
        assertThat(c.fit().b1()).isCloseTo(25, within(1e-9));
        assertThat(c.fit().b2()).isCloseTo(3, within(1e-9));
        assertThat(c.samples()).hasSizeBetween(11, 12);   // 10 evenly spaced + 2 heavy (one may coincide)
        assertThat(c.samples().stream().map(s -> s.result().users()).distinct().count()).isGreaterThan(2);
        assertThat(processed).hasSize(c.samples().size() + 2);   // + 2 warm-up ranges, timing discarded
        long heaviest = POPULATION.user(1).ordersPlaced();
        assertThat(c.samples()).anyMatch(s -> s.result().orders() >= heaviest);
        CostModel latest = store.latest().orElseThrow();
        assertThat(latest.modelId()).isEqualTo(c.model().modelId());
        assertThat(latest.perUserMicros()).isCloseTo(25, within(1e-9));
    }

    @Test
    void aFitWithANonPositiveCoefficientIsRejectedAndNotStored() {
        RangeWork noise = (start, resumeAfter, end, guard) -> {
            long[] uo = count(start, end);
            return new RangeResult(uo[0], uo[1], uo[0], 0, 0, (5_000_000 - 10 * uo[1]) * 1_000);
        };
        assertThatThrownBy(() -> new CostCalibrator(reader, noise, store).calibrate(new CalibrateProperties(100, 10, 2, 0)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("calibration rejected");
        assertThat(store.latest()).isEmpty();
    }

    @Test
    void choosesEvenlySpacedRangesPlusTheHeaviestInKeyOrder() {
        List<ShardSpec> candidates = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            candidates.add(new ShardSpec(i, null, null, 10, i == 7 ? 1_000 : i == 2 ? 500 : 10, 0));
        }
        // evenly spaced, sizes 1, 2, 4: [1], [4-5], [7-10]; heaviest: [7] and [2] alone
        List<ShardSpec> chosen = CostCalibrator.choose(candidates, 3, 2);
        assertThat(chosen).extracting(ShardSpec::shardNo).containsExactly(1, 2, 4, 7, 7);
        assertThat(chosen).extracting(ShardSpec::users).containsExactly(10L, 10L, 20L, 10L, 40L);
        assertThat(chosen.get(4).orders()).isEqualTo(1_000 + 3 * 10);
    }

    /** Users and orders of the range, from the model. IDs of one population share one format, so Java's order is the database's. */
    private static long[] count(String start, String end) {
        long users = 0;
        long orders = 0;
        for (var u : POPULATION) {
            if ((start == null || u.userId().compareTo(start) >= 0) && (end == null || u.userId().compareTo(end) < 0)) {
                users++;
                orders += u.ordersPlaced();
            }
        }
        return new long[] {users, orders};
    }
}
