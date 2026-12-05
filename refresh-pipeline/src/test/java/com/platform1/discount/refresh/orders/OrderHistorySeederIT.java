package com.platform1.discount.refresh.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import com.platform1.discount.refresh.TestDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OrderHistorySeederIT {

    private static final Instant AS_OF = Instant.parse("2026-11-30T00:00:00Z");
    private static final SyntheticPopulation POPULATION =
            new SyntheticPopulation(new PopulationParameters(3_000, 1.0, 4.0, 0.10, 730, 42L, AS_OF));

    private final DataSource dataSource = TestDatabase.dataSource();
    private final OrderHistorySeeder seeder = new OrderHistorySeeder(dataSource);

    @BeforeEach
    void knownUsersHoldThePopulation() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("TRUNCATE refresh.order_history, known_users");
        }
        writeKnownUsers(POPULATION);
    }

    @Test
    void writesEveryOrderOfEveryUserAndEachHistoryImpliesTheUsersEntitlement() throws SQLException {
        OrderSeedReport report = seeder.seed(POPULATION, false);

        long expectedOrders = 0;
        for (SyntheticUser u : POPULATION) {
            expectedOrders += u.ordersPlaced();
        }
        assertThat(report.users()).isEqualTo(3_000);
        assertThat(report.orders()).isEqualTo(expectedOrders);
        assertThat(report.replacedRows()).isZero();

        // Per user, from the table: orders, cancelled, the version, the last order time.
        Map<String, long[]> perUser = new HashMap<>();
        Map<String, Instant> lastOrder = new HashMap<>();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT user_id, count(*), count(*) FILTER (WHERE status = 'CANCELLED'), "
                     + "max(state_version), max(placed_at), max(order_seq) FROM refresh.order_history GROUP BY user_id")) {
            while (rs.next()) {
                perUser.put(rs.getString(1), new long[] {rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(6)});
                lastOrder.put(rs.getString(1), rs.getTimestamp(5).toInstant());
            }
        }
        assertThat(perUser).hasSize(3_000);
        for (SyntheticUser u : POPULATION) {
            long[] row = perUser.get(u.userId());
            assertThat(row).as(u.userId()).containsExactly(u.ordersPlaced(), u.cancelled(), u.version(), u.ordersPlaced());
            assertThat(lastOrder.get(u.userId())).isEqualTo(u.updatedAt());
        }
    }

    @Test
    void anExistingHistoryIsRefusedUnlessReplacedAndAReplaceLeavesNoDuplicates() throws SQLException {
        long first = seeder.seed(POPULATION, false).orders();

        assertThatThrownBy(() -> seeder.seed(POPULATION, false))
                .isInstanceOf(OrderSeedRefusedException.class).hasMessageContaining("--seed.replace=true");

        OrderSeedReport replaced = seeder.seed(POPULATION, true);
        assertThat(replaced.replacedRows()).isEqualTo(first);
        assertThat(replaced.orders()).isEqualTo(first);
        assertThat(count("SELECT count(*) FROM refresh.order_history")).isEqualTo(first);
    }

    @Test
    void knownUsersOfAnotherPopulationAreRefusedAndNothingIsWritten() throws SQLException {
        SyntheticPopulation otherSeed =
                new SyntheticPopulation(new PopulationParameters(3_000, 1.0, 4.0, 0.10, 730, 43L, AS_OF));
        assertThatThrownBy(() -> seeder.seed(otherSeed, false))
                .isInstanceOf(OrderSeedRefusedException.class).hasMessageContaining("known_users is not this population");

        SyntheticPopulation otherSize =
                new SyntheticPopulation(new PopulationParameters(2_999, 1.0, 4.0, 0.10, 730, 42L, AS_OF));
        assertThatThrownBy(() -> seeder.seed(otherSize, false))
                .isInstanceOf(OrderSeedRefusedException.class).hasMessageContaining("holds 3000 synthetic users");

        assertThat(count("SELECT count(*) FROM refresh.order_history")).isZero();
    }

    @Test
    void aFailurePartWayRollsBackTheWholeSeedIncludingTheTruncate() throws SQLException {
        long first = seeder.seed(POPULATION, false).orders();
        int[] users = {0};

        assertThatThrownBy(() -> seeder.seed(POPULATION, u -> {
            if (++users[0] == 2_000) {
                throw new IllegalStateException("generator failed");
            }
            return OrderHistoryModel.orders(u);
        }, true)).isInstanceOf(IllegalStateException.class).hasMessage("generator failed");

        assertThat(count("SELECT count(*) FROM refresh.order_history")).isEqualTo(first);
    }

    @Test
    void aSecondSeedAtTheSameTimeIsRefused() throws SQLException {
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement s = holder.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                s.setLong(1, OrderHistorySeeder.LOCK_KEY);
                s.execute();
            }
            assertThatThrownBy(() -> seeder.seed(POPULATION, false))
                    .isInstanceOf(OrderSeedRefusedException.class).hasMessageContaining("another order seed");
            holder.rollback();
        }
    }

    @Test
    void theFingerprintSamplesTheHeaviestUsersTheLastAndEvenlyBetween() {
        assertThat(OrderHistorySeeder.sampleRanks(5_000_000)).hasSize(100).startsWith(1).endsWith(5_000_000);
        assertThat(OrderHistorySeeder.sampleRanks(3)).containsExactly(1, 2, 3);
    }

    @Test
    void aHistoryWithAnUnknownStatusIsRejectedByTheTable() {
        assertThatThrownBy(() -> seeder.seed(POPULATION,
                u -> Stream.of(new SyntheticOrder(u.userId(), 1, "SHIPPED", AS_OF, 1)), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("order_history_status_check");
    }

    private long count(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void writeKnownUsers(SyntheticPopulation population) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement s = c.prepareStatement("INSERT INTO known_users (user_id, created_at) VALUES (?, ?)")) {
            for (SyntheticUser u : population) {
                s.setString(1, u.userId());
                s.setTimestamp(2, Timestamp.from(u.registeredAt()));
                s.addBatch();
            }
            s.executeBatch();
        }
    }
}
