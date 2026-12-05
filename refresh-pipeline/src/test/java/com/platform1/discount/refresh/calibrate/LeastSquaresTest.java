package com.platform1.discount.refresh.calibrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.platform1.discount.refresh.calibrate.LeastSquares.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class LeastSquaresTest {

    @Test
    void recoversExactCoefficientsFromNoiselessData() {
        List<Point> points = new ArrayList<>();
        for (int users = 1_000; users <= 5_000; users += 1_000) {
            for (long orders : new long[] {3_000, 20_000, 900_000}) {
                points.add(new Point(users, orders, 2_000 + 7.5 * users + 1.25 * orders));
            }
        }
        LeastSquares.Fit fit = LeastSquares.fit(points);
        assertThat(fit.b0()).isCloseTo(2_000, within(1e-3));
        assertThat(fit.b1()).isCloseTo(7.5, within(1e-9));
        assertThat(fit.b2()).isCloseTo(1.25, within(1e-9));
        assertThat(fit.rSquared()).isCloseTo(1, within(1e-12));
    }

    @Test
    void withNoiseTheFitIsCloseAndRSquaredBelowOne() {
        SplittableRandom random = new SplittableRandom(1);
        List<Point> points = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            double users = random.nextDouble(1_000, 6_000);
            double orders = random.nextDouble(2_000, 1_000_000);
            points.add(new Point(users, orders, 7.5 * users + 1.25 * orders + random.nextGaussian() * 5_000));
        }
        LeastSquares.Fit fit = LeastSquares.fit(points);
        assertThat(fit.b1()).isCloseTo(7.5, within(1.0));
        assertThat(fit.b2()).isCloseTo(1.25, within(0.01));
        assertThat(fit.rSquared()).isLessThan(1).isGreaterThan(0.99);
    }

    @Test
    void tooFewOrDependentSamplesAreRefused() {
        assertThatThrownBy(() -> LeastSquares.fit(List.of(new Point(1, 1, 1), new Point(2, 2, 2))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least 3");
        // orders always 4 x users: the two effects cannot be told apart
        List<Point> dependent = List.of(new Point(1, 4, 10), new Point(2, 8, 19), new Point(3, 12, 31), new Point(5, 20, 50));
        assertThatThrownBy(() -> LeastSquares.fit(dependent))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("dependent");
    }

    @Test
    void constantYGivesRSquaredOne() {
        LeastSquares.Fit fit = LeastSquares.fit(List.of(new Point(1, 5, 3), new Point(2, 1, 3), new Point(4, 9, 3)));
        assertThat(fit.rSquared()).isEqualTo(1);
    }
}
