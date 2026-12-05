package com.platform1.discount.refresh.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class CostModelAndSummaryTest {

    @Test
    void costsAreLinearInUsersAndOrders() {
        CostModel m = new CostModel(1, 100, 10, 2);
        assertThat(m.userCost(5)).isEqualTo(20);
        assertThat(m.rangeCost(3, 7)).isEqualTo(100 + 30 + 14);
    }

    @Test
    void aNegativeFittedInterceptNeverGivesANegativeEstimate() {
        CostModel m = new CostModel(2, -899, 27, 0.39);
        assertThat(m.rangeCost(0, 0)).isZero();
        assertThat(m.rangeCost(100, 0)).isEqualTo(-899 + 2_700);
    }

    @Test
    void nonPositiveOrNonFiniteCoefficientsAreRefused() {
        assertThatThrownBy(() -> new CostModel(1, 0, 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CostModel(1, 0, 1, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CostModel(1, 0, Double.NaN, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CostModel(1, 0, 1, Double.POSITIVE_INFINITY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CostModel(1, Double.NaN, 1, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theSummaryIsMinMedianMaxAndTheirRatio() {
        PlanSummary s = PlanSummary.of(List.of(4.0, 1.0, 2.0, 8.0, 2.0), Double::doubleValue);
        assertThat(s).isEqualTo(new PlanSummary(5, 1, 2, 8));
        assertThat(s.maxOverMedian()).isEqualTo(4);
        assertThat(s.toString()).isEqualTo("shards=5 min=1 median=2 max=8 max/median=4.00");
        assertThat(PlanSummary.total(List.of(1.5, 2.5), Double::doubleValue)).isEqualTo(4);
        assertThat(new PlanSummary(1, 0, 0, 0).maxOverMedian()).isInfinite();
        assertThatThrownBy(() -> PlanSummary.of(List.<Double>of(), Double::doubleValue))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
