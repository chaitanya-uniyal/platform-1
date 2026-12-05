package com.platform1.discount.refresh.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import com.platform1.discount.refresh.calibrate.LeastSquares;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PlanStoreIT {

    private final DataSource dataSource = TestDatabase.dataSource();
    private final PlanStore store = new PlanStore(dataSource);
    private CostModel model;

    @BeforeEach
    void aModel() throws SQLException {
        TestPopulation.seed(dataSource, TestPopulation.of(100, 3L));
        model = new CostModelStore(dataSource).save(new LeastSquares.Fit(10, 2, 1, 0.9), 5, 100, 400);
    }

    @Test
    void aPlanIsSavedWholeAndReadBackInOrder() {
        List<ShardSpec> shards = List.of(new ShardSpec(1, null, "usr-050", 49, 200, 300),
                new ShardSpec(2, "usr-050", null, 51, 210, 320));
        long cycle = store.save(PlanStrategy.COST, 300, model, new UserCostReader.Totals(100, 410), shards);

        assertThat(store.shards(cycle)).isEqualTo(shards);
        store.recordMeasurement(cycle, 2, 17, 51, 210);
        assertThatThrownBy(() -> store.recordMeasurement(cycle, 3, 1, 1, 1))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no shard 3");
        assertThat(store.shards(cycle + 1)).isEmpty();
    }

    @Test
    void aPlanWithAGapIsRefusedAndNothingIsSaved() throws SQLException {
        List<ShardSpec> gap = List.of(new ShardSpec(1, null, "usr-030", 1, 1, 1), new ShardSpec(2, "usr-060", null, 1, 1, 1));
        assertThatThrownBy(() -> store.save(PlanStrategy.COST, 1, model, new UserCostReader.Totals(2, 2), gap))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.cycles")).isZero();
    }

    /** A range the database rejects (start >= end in its collation) rolls the whole plan back. */
    @Test
    void aRangeTheDatabaseRejectsRollsTheWholePlanBack() throws SQLException {
        List<ShardSpec> backwards = List.of(new ShardSpec(1, null, "usr-080", 1, 1, 1),
                new ShardSpec(2, "usr-080", "usr-020", 1, 1, 1), new ShardSpec(3, "usr-020", null, 1, 1, 1));
        assertThatThrownBy(() -> store.save(PlanStrategy.COST, 1, model, new UserCostReader.Totals(3, 3), backwards))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("shards_check");
        assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM refresh.cycles")).isZero();
    }
}
