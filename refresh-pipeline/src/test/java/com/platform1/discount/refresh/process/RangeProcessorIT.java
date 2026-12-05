package com.platform1.discount.refresh.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import com.platform1.discount.refresh.plan.CostModel;
import com.platform1.discount.refresh.plan.PlanStrategy;
import com.platform1.discount.refresh.plan.ShardPlanner;
import com.platform1.discount.refresh.plan.ShardSpec;
import com.platform1.discount.refresh.plan.UserCostReader;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RangeProcessorIT {

    private static final SyntheticPopulation POPULATION = TestPopulation.of(2_000, 21L);
    private static final Instant NOW = Instant.parse("2026-12-05T00:00:00Z");

    private final DataSource dataSource = TestDatabase.dataSource();
    private final RangeProcessor processor =
            new RangeProcessor(dataSource, new ProcessProperties(100, 250), Clock.fixed(NOW, ZoneOffset.UTC), 1);

    @BeforeEach
    void seeded() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION, false);   // every write is an insert
    }

    /** Ranges of a plan (unbounded ends included) together process every user exactly once. */
    @Test
    void theShardsOfAPlanProcessEveryUserExactlyOnce() throws SQLException {
        UserCostReader reader = new UserCostReader(dataSource);
        CostModel model = new CostModel(0, 0, 1, 1);
        List<ShardSpec> shards = reader.withUsers(it -> ShardPlanner.plan(it, model, PlanStrategy.EQUAL_USERS, 300));
        assertThat(shards).hasSize(7);

        long users = 0;
        long orders = 0;
        for (ShardSpec s : shards) {
            RangeResult r = processor.process(s.startKey(), s.endKey());
            assertThat(r.users()).as("shard %d", s.shardNo()).isEqualTo(s.users());
            assertThat(r.orders()).isEqualTo(s.orders());
            assertThat(r.written() + r.skipped()).isEqualTo(r.users());
            assertThat(r.totalNanos()).isGreaterThanOrEqualTo(r.writeNanos()).isPositive();
            assertThat(r.readNanos()).isEqualTo(r.totalNanos() - r.writeNanos());
            users += r.users();
            orders += r.orders();
        }
        assertThat(users).isEqualTo(2_000);
        assertThat(orders).isEqualTo(reader.totals().orders());
        assertThat(TestPopulation.count(dataSource,
                "SELECT count(*) FROM entitlements WHERE updated_at = '2026-12-05T00:00:00Z'")).isEqualTo(2_000);
        for (SyntheticUser u : POPULATION) {
            assertThat(TestPopulation.count(dataSource, "SELECT count(*) FROM entitlements WHERE user_id = '"
                    + u.userId() + "' AND version = " + u.version() + " AND repeat_tier = '" + u.repeatTier() + "'"))
                    .isEqualTo(1);
        }
    }

    @Test
    void aBoundedRangeIsStartInclusiveEndExclusive() {
        String a = POPULATION.userId(1);   // usr-0001
        String c = "usr-0004";
        RangeResult r = processor.process("usr-0001", c);
        assertThat(a).isEqualTo("usr-0001");
        assertThat(r.users()).isEqualTo(3);   // 0001, 0002, 0003
        assertThat(processor.process(null, "usr-0001").users()).isZero();
        assertThat(processor.process("usr-2000", null).users()).isEqualTo(1);
        assertThat(processor.process(null, null).users()).isEqualTo(2_000);
        // a resume reads strictly after the checkpoint
        assertThat(processor.process("usr-0001", "usr-0002", "usr-0004", BatchGuard.NONE).users()).isEqualTo(1);
        assertThat(processor.process(null, "usr-1990", null, BatchGuard.NONE).users()).isEqualTo(10);
    }

    @Test
    void anythingButOldOnlyIsRefused() throws SQLException {
        TestPopulation.execute(dataSource, "UPDATE migration_settings SET setting_value = 'DUAL_OLD_PRIMARY' "
                + "WHERE setting_key = 'entitlement-write-strategy'");
        assertThatThrownBy(() -> processor.process(null, null))
                .isInstanceOf(RefreshRefusedException.class).hasMessageContaining("DUAL_OLD_PRIMARY");
        assertThat(TestPopulation.count(dataSource,
                "SELECT count(*) FROM entitlements WHERE updated_at = '2026-12-05T00:00:00Z'")).isZero();
    }

    @Test
    void theReadStatementHasOneShapePerBound() {
        assertThat(RangeProcessor.readSql(null, null, null)).doesNotContain("WHERE");
        assertThat(RangeProcessor.readSql("a", null, null)).contains("WHERE user_id >= ?").doesNotContain("<");
        assertThat(RangeProcessor.readSql(null, null, "b")).contains("WHERE user_id < ?").doesNotContain(">=");
        assertThat(RangeProcessor.readSql("a", null, "b")).contains("WHERE user_id >= ? AND user_id < ?");
        assertThat(RangeProcessor.readSql("a", "c", "b")).contains("WHERE user_id > ? AND user_id < ?");
        assertThat(RangeProcessor.readSql(null, "c", null)).contains("WHERE user_id > ?").doesNotContain("<");
    }
}
