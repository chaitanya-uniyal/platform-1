package com.platform1.discount.migration.scylla;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.TestScylla;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.scylladb.ScyllaDBContainer;

class CqlMigratorIT {

    static ScyllaDBContainer scylla;
    static CqlSession session;
    static final AtomicInteger KEYSPACES = new AtomicInteger();

    @BeforeAll
    static void start() {
        scylla = TestScylla.shared();
        session = TestScylla.session(scylla);
    }

    @AfterAll
    static void stop() {
        session.close();
    }

    /** Each test gets its own keyspace, so the tests are independent on one node. */
    static CqlMigrator migrator(String keyspace) {
        return new CqlMigrator(session, keyspace, 1, TestScylla.DATACENTER);
    }

    static String freshKeyspace() {
        return "it_" + KEYSPACES.incrementAndGet();
    }

    static CqlMigration v(int version, String cql, String keyspace) {
        return CqlMigration.parse("V" + version + "__t.cql", cql, keyspace);
    }

    @Test
    void theShippedSchemaAppliesOnceAndTheTableAcceptsAVersionedWrite() {
        String ks = freshKeyspace();
        List<CqlMigration> shipped = CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, ks);

        assertThat(migrator(ks).migrate(shipped)).contains(1);
        assertThat(migrator(ks).migrate(shipped)).isEmpty();

        session.execute("INSERT INTO " + ks + ".entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at) "
                + "VALUES ('usr-1', false, 'GOLD', 12, toTimestamp(now())) USING TIMESTAMP 12");
        assertThat(session.execute("SELECT version, writetime(repeat_tier) AS wt FROM " + ks + ".entitlements WHERE user_id = 'usr-1'")
                .one().getLong("wt")).isEqualTo(12L);
        String compaction = session.execute("SELECT compaction FROM system_schema.tables WHERE keyspace_name = ? AND table_name = 'entitlements'", ks)
                .one().getMap("compaction", String.class, String.class).get("class");
        assertThat(compaction).contains("LeveledCompactionStrategy");
        assertThat(session.execute("SELECT version, description FROM " + ks + ".schema_history").all()).hasSize(shipped.size());
    }

    @Test
    void newMigrationsApplyInVersionOrder() {
        String ks = freshKeyspace();
        CqlMigration v1 = v(1, "CREATE TABLE IF NOT EXISTS ${keyspace}.a (id text PRIMARY KEY);", ks);
        CqlMigration v2 = v(2, "ALTER TABLE ${keyspace}.a WITH comment = 'second';", ks);

        assertThat(migrator(ks).migrate(List.of(v2, v1))).containsExactly(1, 2);
        assertThat(session.execute("SELECT comment FROM system_schema.tables WHERE keyspace_name = ? AND table_name = 'a'", ks)
                .one().getString("comment")).isEqualTo("second");
    }

    @Test
    void anEditedAppliedMigrationIsRefused() {
        String ks = freshKeyspace();
        migrator(ks).migrate(List.of(v(1, "CREATE TABLE IF NOT EXISTS ${keyspace}.a (id text PRIMARY KEY);", ks)));

        CqlMigration edited = v(1, "CREATE TABLE IF NOT EXISTS ${keyspace}.a (id text PRIMARY KEY, x int);", ks);
        assertThatThrownBy(() -> migrator(ks).migrate(List.of(edited))).hasMessageContaining("changed after it was applied");
    }

    @Test
    void anOlderBuildAndAnOutOfOrderVersionAreRefused() {
        String ks = freshKeyspace();
        CqlMigration v1 = v(1, "CREATE TABLE IF NOT EXISTS ${keyspace}.a (id text PRIMARY KEY);", ks);
        CqlMigration v3 = v(3, "CREATE TABLE IF NOT EXISTS ${keyspace}.c (id text PRIMARY KEY);", ks);
        CqlMigration v2 = v(2, "CREATE TABLE IF NOT EXISTS ${keyspace}.b (id text PRIMARY KEY);", ks);
        migrator(ks).migrate(List.of(v1, v3));

        assertThatThrownBy(() -> migrator(ks).migrate(List.of(v1))).hasMessageContaining("missing from this build");
        assertThatThrownBy(() -> migrator(ks).migrate(List.of(v1, v2, v3))).hasMessageContaining("out of order");
        assertThatThrownBy(() -> migrator(ks).migrate(List.of(v1, v3, v3))).hasMessageContaining("two migration files");
    }

    @Test
    void aMigrationThatDiedHalfWayIsSafeToRunAgain() {
        String ks = freshKeyspace();
        // Simulate a crash after the first statement: it ran, but no schema_history row was written.
        migrator(ks).migrate(List.of());
        session.execute("CREATE TABLE IF NOT EXISTS " + ks + ".a (id text PRIMARY KEY)");
        CqlMigration v1 = v(1, """
                CREATE TABLE IF NOT EXISTS ${keyspace}.a (id text PRIMARY KEY);
                CREATE TABLE IF NOT EXISTS ${keyspace}.b (id text PRIMARY KEY);
                """, ks);

        assertThat(migrator(ks).migrate(List.of(v1))).containsExactly(1);
        assertThat(session.execute("SELECT table_name FROM system_schema.tables WHERE keyspace_name = ?", ks).all())
                .extracting(r -> r.getString("table_name")).contains("a", "b", "schema_history");
    }

    /** ScyllaDB has no ADD IF NOT EXISTS: the migrator adds only the missing columns, so a re-run is safe (I2 Phase 8). */
    @Test
    void addColumnsAddsOnlyWhatIsMissingSoAReRunIsSafe() {
        String ks = freshKeyspace();
        migrator(ks).migrate(List.of());
        session.execute("CREATE TABLE IF NOT EXISTS " + ks + ".a (id text PRIMARY KEY, x text)");
        session.execute("ALTER TABLE " + ks + ".a ADD (y bigint)");   // a crash after part of the work: y exists already
        CqlMigration v1 = v(1, "ALTER TABLE ${keyspace}.a ADD (y bigint, z text);", ks);

        assertThat(migrator(ks).migrate(List.of(v1))).containsExactly(1);
        assertThat(session.execute("SELECT column_name FROM system_schema.columns WHERE keyspace_name = ? AND table_name = 'a'", ks)
                .all()).extracting(r -> r.getString("column_name")).containsExactlyInAnyOrder("id", "x", "y", "z");
    }
}
