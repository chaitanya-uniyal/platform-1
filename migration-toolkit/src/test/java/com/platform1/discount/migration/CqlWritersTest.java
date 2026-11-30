package com.platform1.discount.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * "Every writer of ScyllaDB's entitlements table writes USING TIMESTAMP = version" was a convention (I2 Phase 2 open
 * issue): a server-timestamped write beats every real version forever. This test reads the main sources of all three
 * modules and fails when a NEW place writes that table: it must go through ScyllaEntitlementStore, or be added here
 * with a reason. (A source scan, not a proof: a statement assembled at run time could hide from it.)
 */
class CqlWritersTest {

    /** CQL that names the keyspace-qualified table (".entitlements" in a string) and writes to it. */
    static final Pattern CQL_TABLE = Pattern.compile("\"\\.entitlements\\b");   // a string starting ".entitlements: keyspace + ".entitlements"
    static final Pattern WRITE = Pattern.compile("\"\\s*(INSERT INTO|UPDATE|DELETE FROM)\\s");

    /** The only files allowed to write it, and why. */
    static final Map<String, String> ALLOWED = Map.of(
            "ScyllaEntitlementStore.java", "the store: every write USING TIMESTAMP = version",
            "BenchLoader.java", "benchmark loader, USING TIMESTAMP; refused on the migration keyspace",
            "CqlStoreClient.java", "benchmark, incl. the rejected LWT design; refused on the migration keyspace");

    @Test
    void onlyTheStoreAndTheFencedBenchmarkWriteTheEntitlementsTable() throws IOException {
        List<String> writers;
        try (Stream<Path> files = Stream.of("../migration-core", "../migration-toolkit", "../discount-service")
                .map(m -> Path.of(m, "src/main/java")).flatMap(CqlWritersTest::javaFiles)) {
            writers = files.filter(CqlWritersTest::writesTheCqlTable).map(p -> p.getFileName().toString()).sorted()
                    .collect(Collectors.toList());
        }
        assertThat(writers).containsExactlyInAnyOrderElementsOf(ALLOWED.keySet());
    }

    @Test
    void theStoreStampsEveryWriteWithTheVersion() throws IOException {
        String store = Files.readString(Path.of("../migration-core/src/main/java/com/platform1/discount/migration/scylla/ScyllaEntitlementStore.java"));
        assertThat(store).contains("USING TIMESTAMP ?").contains("e.version());");
    }

    static Stream<Path> javaFiles(Path root) {
        try {
            return Files.walk(root).filter(p -> p.toString().endsWith(".java")).toList().stream();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static boolean writesTheCqlTable(Path file) {
        try {
            String src = Files.readString(file);
            return CQL_TABLE.matcher(src).find() && WRITE.matcher(src).find();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
