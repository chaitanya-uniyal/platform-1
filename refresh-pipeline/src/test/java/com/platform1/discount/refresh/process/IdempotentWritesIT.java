package com.platform1.discount.refresh.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import com.platform1.discount.refresh.TestDatabase;
import com.platform1.discount.refresh.TestPopulation;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The write rule of a refresh (Phase 5), on a population whose stored entitlements already equal the history (as the
 * live data does): a row is written only if the refresh changes it, and a written row carries the cycle's stamp.
 */
class IdempotentWritesIT {

    private static final SyntheticPopulation POPULATION = TestPopulation.of(2_000, 29L);
    private static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");

    private final DataSource dataSource = TestDatabase.dataSource();

    @BeforeEach
    void seeded() throws SQLException {
        TestPopulation.seed(dataSource, POPULATION);
    }

    /** A replay of an unchanged history writes nothing: no new row versions, no stamp, updated_at untouched. */
    @Test
    void aRefreshOfUnchangedRowsWritesNothing() throws SQLException {
        RangeResult first = cycle(7).process(null, null);
        RangeResult replay = cycle(7).process(null, null);

        for (RangeResult r : new RangeResult[] {first, replay}) {
            assertThat(r.users()).isEqualTo(2_000);
            assertThat(r.written()).isZero();
            assertThat(r.skipped()).isEqualTo(2_000);
        }
        assertThat(count("SELECT count(*) FROM entitlements WHERE refresh_cycle_id IS NOT NULL OR updated_at = '" + NOW + "'"))
                .isZero();
        // Not even locked: an upsert that skips still locks the row, which rewrites its header (WAL, a dirty page).
        // Phase 5 measured 616 MB of WAL for an unchanged cycle before unchanged rows were left out of the batch.
        assertThat(count("SELECT count(*) FROM entitlements WHERE xmax <> '0'")).isZero();
    }

    /** Drift (a wrong row, a missing row, an older row) is repaired and stamped; nothing else is touched. */
    @Test
    void driftIsRepairedAndStampedAndOnlyThat() throws SQLException {
        SyntheticUser wrong = POPULATION.user(1);
        SyntheticUser missing = POPULATION.user(2);
        SyntheticUser older = POPULATION.user(3);
        SyntheticUser newer = POPULATION.user(4);
        execute("UPDATE entitlements SET repeat_tier = 'NONE' WHERE user_id = '" + wrong.userId() + "'");
        execute("DELETE FROM entitlements WHERE user_id = '" + missing.userId() + "'");
        execute("UPDATE entitlements SET version = version - 1 WHERE user_id = '" + older.userId() + "'");
        execute("UPDATE entitlements SET version = version + 5, repeat_tier = 'NONE' WHERE user_id = '" + newer.userId() + "'");

        RangeResult r = cycle(7).process(null, null);

        assertThat(r.written()).isEqualTo(3);
        assertThat(r.skipped()).isEqualTo(1_997);
        assertThat(count("SELECT count(*) FROM entitlements WHERE refresh_cycle_id = 7 AND updated_at = '" + NOW + "'"))
                .isEqualTo(3);
        for (SyntheticUser u : new SyntheticUser[] {wrong, missing, older}) {
            assertThat(row(u.userId())).isEqualTo(u.repeatTier() + "," + u.version() + ",7");
        }
        assertThat(row(newer.userId())).isEqualTo("NONE," + (newer.version() + 5) + ",null");   // an event was newer
    }

    /**
     * Two cycles with different rules: a row changed by cycle 9 is not set back by a late writer of cycle 8; a later
     * cycle (10) and a replay of cycle 9 itself may overwrite it.
     */
    @Test
    void anOlderCycleNeverOverwritesANewerCyclesChangeButTheSameOrALaterCycleDoes() throws SQLException {
        SyntheticUser u = POPULATION.user(1);
        String id = u.userId();
        String ruled = u.repeatTier().equals("GOLD") ? "SILVER" : "GOLD";   // "cycle 9's result under new rules"
        execute("UPDATE entitlements SET repeat_tier = '" + ruled + "', refresh_cycle_id = 9 WHERE user_id = '" + id + "'");

        assertThat(cycle(8).process(id, id + "~").written()).isZero();          // late, older: kept
        assertThat(row(id)).isEqualTo(ruled + "," + u.version() + ",9");

        assertThat(cycle(9).process(id, id + "~").written()).isEqualTo(1);       // a replay of 9 overwrites its own output
        assertThat(row(id)).isEqualTo(u.repeatTier() + "," + u.version() + ",9");

        execute("UPDATE entitlements SET repeat_tier = '" + ruled + "' WHERE user_id = '" + id + "'");
        assertThat(cycle(10).process(id, id + "~").written()).isEqualTo(1);      // a later cycle overwrites
        assertThat(row(id)).isEqualTo(u.repeatTier() + "," + u.version() + ",10");
    }

    @Test
    void aNegativeStampIsRefused() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new RangeProcessor(dataSource,
                new ProcessProperties(1, 1), Clock.systemUTC(), -1)).isInstanceOf(IllegalArgumentException.class);
    }

    private RangeProcessor cycle(long cycleId) {
        return new RangeProcessor(dataSource, new ProcessProperties(100, 500), Clock.fixed(NOW, ZoneOffset.UTC), cycleId);
    }

    private String row(String userId) throws SQLException {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement(
                "SELECT repeat_tier, version, refresh_cycle_id FROM entitlements WHERE user_id = ?")) {
            s.setString(1, userId);
            try (var rs = s.executeQuery()) {
                return rs.next() ? rs.getString(1) + "," + rs.getLong(2) + "," + rs.getObject(3) : null;
            }
        }
    }

    private long count(String sql) throws SQLException {
        return TestPopulation.count(dataSource, sql);
    }

    private void execute(String sql) throws SQLException {
        TestPopulation.execute(dataSource, sql);
    }
}
