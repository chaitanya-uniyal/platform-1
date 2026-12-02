package com.platform1.discount.migration.scylla;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CqlMigrationTest {

    @Test
    void parsesStatementsSkipsCommentsAndFillsInTheKeyspace() {
        CqlMigration m = CqlMigration.parse("V3__add_things.cql", """
                -- a comment
                CREATE TABLE IF NOT EXISTS ${keyspace}.a (
                    id text PRIMARY KEY
                );

                ALTER TABLE ${keyspace}.a WITH comment = 'x';
                """, "ks");

        assertThat(m.version()).isEqualTo(3);
        assertThat(m.description()).isEqualTo("add things");
        assertThat(m.statements()).containsExactly(
                "CREATE TABLE IF NOT EXISTS ks.a ( id text PRIMARY KEY )",
                "ALTER TABLE ks.a WITH comment = 'x'");
        assertThat(m.checksum()).hasSize(64);
    }

    @Test
    void theChecksumIgnoresTheKeyspaceButNotTheContent() {
        String cql = "CREATE TABLE IF NOT EXISTS ${keyspace}.a (id text PRIMARY KEY);";
        assertThat(CqlMigration.parse("V1__a.cql", cql, "one").checksum())
                .isEqualTo(CqlMigration.parse("V1__a.cql", cql, "two").checksum())
                .isNotEqualTo(CqlMigration.parse("V1__a.cql", cql + "\n", "one").checksum());
    }

    @Test
    void rejectsBadNamesNonIdempotentStatementsAndUnfinishedFiles() {
        String ok = "CREATE TABLE IF NOT EXISTS ${keyspace}.a (id text PRIMARY KEY);";
        for (String name : List.of("V0__a.cql", "v1__a.cql", "V1_a.cql", "V1__a.sql", "V1__a b.cql")) {
            assertThatThrownBy(() -> CqlMigration.parse(name, ok, "ks")).as(name).hasMessageContaining("named");
        }
        for (String body : List.of("CREATE TABLE ${keyspace}.a (id text PRIMARY KEY);",
                "DROP TABLE ${keyspace}.a;", "INSERT INTO ${keyspace}.a (id) VALUES ('x');",
                "TRUNCATE ${keyspace}.a;")) {
            assertThatThrownBy(() -> CqlMigration.parse("V1__a.cql", body, "ks")).as(body).hasMessageContaining("idempotent");
        }
        assertThatThrownBy(() -> CqlMigration.parse("V1__a.cql", ok + "\nCREATE TABLE IF NOT EXISTS ks.b (id text PRIMARY KEY)", "ks"))
                .hasMessageContaining("does not end");
        assertThatThrownBy(() -> CqlMigration.parse("V1__a.cql", "-- only a comment\n", "ks")).hasMessageContaining("no statements");
    }

    @Test
    void addColumnsIsAcceptedAndParsedButOnlyInItsSimpleForm() {
        CqlMigration m = CqlMigration.parse("V3__a.cql", "ALTER TABLE ${keyspace}.t ADD (a text, b_2 bigint);", "ks");
        CqlMigration.AddColumns add = CqlMigration.AddColumns.parse(m.statements().get(0)).orElseThrow();
        assertThat(add.keyspace()).isEqualTo("ks");
        assertThat(add.table()).isEqualTo("t");
        assertThat(add.columns()).containsExactly(Map.entry("a", "text"), Map.entry("b_2", "bigint"));
        assertThat(add.statementFor(Set.of("b_2"))).isEqualTo("ALTER TABLE ks.t ADD (b_2 bigint)");
        for (String body : List.of("ALTER TABLE ${keyspace}.t ADD (m map<text, int>);",   // a type with a comma
                "ALTER TABLE ${keyspace}.t ADD (a text, a bigint);", "ALTER TABLE t ADD (a text);",
                "ALTER TABLE ${keyspace}.t DROP a;")) {
            assertThatThrownBy(() -> CqlMigration.parse("V3__a.cql", body, "ks")).as(body).hasMessageContaining("idempotent");
        }
    }

    @Test
    void theShippedMigrationsParse() {
        List<CqlMigration> migrations = CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, "discount");
        assertThat(migrations).extracting(CqlMigration::version).contains(1);
        assertThat(migrations.get(0).statements().get(0)).startsWith("CREATE TABLE IF NOT EXISTS discount.entitlements");
    }

    @Test
    void theMigratorRejectsUnsafeKeyspacesBadReplicationAndDatacenters() {
        assertThatThrownBy(() -> new CqlMigrator(null, "discount; DROP KEYSPACE x", 1, "dc1")).hasMessageContaining("keyspace");
        assertThatThrownBy(() -> new CqlMigrator(null, null, 1, "dc1")).hasMessageContaining("keyspace");
        assertThatThrownBy(() -> new CqlMigrator(null, "discount", 0, "dc1")).hasMessageContaining("replication");
        assertThatThrownBy(() -> new CqlMigrator(null, "discount", 1, "dc1'}; DROP")).hasMessageContaining("datacenter");
        assertThatThrownBy(() -> new CqlMigrator(null, "discount", 1, null)).hasMessageContaining("datacenter");
    }
}
