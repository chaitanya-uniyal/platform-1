package com.platform1.discount.migration.scylla;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * Versioned schema migrations for ScyllaDB, the CQL counterpart of Flyway (which does not support CQL): the
 * keyspace is created from configuration (replication is a property of the environment, not of the schema), then
 * every {@code V<n>__*.cql} not yet in {@code schema_history} is applied in order and recorded with its checksum.
 *
 * <p>Refuses to run (nothing applied) if an applied migration's file changed, if an applied version is missing from
 * this build (an older toolkit against a newer schema), or if a new version is lower than the highest applied one.
 */
public final class CqlMigrator {

    public static final String DEFAULT_LOCATION = "classpath:cql/V*__*.cql";
    private static final Logger log = LoggerFactory.getLogger(CqlMigrator.class);

    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_]{0,47}");

    private final CqlSession session;
    private final String keyspace;
    private final int replicationFactor;
    private final String datacenter;

    /**
     * @param keyspace          validated: it is concatenated into DDL
     * @param replicationFactor copies of each row in the local datacenter: 1 on a laptop, 3 in production
     */
    public CqlMigrator(CqlSession session, String keyspace, int replicationFactor, String datacenter) {
        if (keyspace == null || !IDENTIFIER.matcher(keyspace).matches()) {
            throw new IllegalArgumentException("keyspace must match " + IDENTIFIER + ", was " + keyspace);
        }
        if (replicationFactor < 1) {
            throw new IllegalArgumentException("replication factor must be >= 1, was " + replicationFactor);
        }
        if (datacenter == null || !datacenter.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("datacenter must be a plain name, was " + datacenter);
        }
        this.session = session;
        this.keyspace = keyspace;
        this.replicationFactor = replicationFactor;
        this.datacenter = datacenter;
    }

    /** @return the versions applied by this run, in order (empty if the schema was already current) */
    public List<Integer> migrate(List<CqlMigration> migrations) {
        String ks = keyspace;
        execute("CREATE KEYSPACE IF NOT EXISTS " + ks + " WITH replication = {'class': 'NetworkTopologyStrategy', '"
                + datacenter + "': " + replicationFactor + "}");
        execute("CREATE TABLE IF NOT EXISTS " + ks + ".schema_history (version int PRIMARY KEY, description text, "
                + "checksum text, applied_at timestamp)");

        Map<Integer, String> applied = new HashMap<>();
        for (Row row : session.execute("SELECT version, checksum FROM " + ks + ".schema_history")) {
            applied.put(row.getInt("version"), row.getString("checksum"));
        }
        List<CqlMigration> sorted = migrations.stream().sorted(Comparator.comparingInt(CqlMigration::version)).toList();
        List<CqlMigration> pending = check(sorted, applied);

        List<Integer> done = new ArrayList<>();
        for (CqlMigration m : pending) {
            log.info("applying V{} {} ({} statements)", m.version(), m.description(), m.statements().size());
            m.statements().forEach(this::apply);
            session.execute(SimpleStatement.newInstance("INSERT INTO " + ks + ".schema_history "
                    + "(version, description, checksum, applied_at) VALUES (?, ?, ?, ?)",
                    m.version(), m.description(), m.checksum(), Instant.now()));
            done.add(m.version());
        }
        log.info("schema of keyspace {} is current: {} applied now, {} before", ks, done.size(), applied.size());
        return done;
    }

    private static List<CqlMigration> check(List<CqlMigration> sorted, Map<Integer, String> applied) {
        Map<Integer, CqlMigration> byVersion = new HashMap<>();
        for (CqlMigration m : sorted) {
            if (byVersion.put(m.version(), m) != null) {
                throw new IllegalStateException("two migration files have version " + m.version());
            }
        }
        int maxApplied = 0;
        for (Map.Entry<Integer, String> a : applied.entrySet()) {
            CqlMigration local = byVersion.get(a.getKey());
            if (local == null) {
                throw new IllegalStateException("V" + a.getKey() + " is applied in the database but missing from this "
                        + "build: is this an older toolkit than the schema?");
            }
            if (!local.checksum().equals(a.getValue())) {
                throw new IllegalStateException("V" + a.getKey() + " changed after it was applied; add a new migration "
                        + "instead of editing an applied one");
            }
            maxApplied = Math.max(maxApplied, a.getKey());
        }
        List<CqlMigration> pending = new ArrayList<>();
        for (CqlMigration m : sorted) {
            if (!applied.containsKey(m.version())) {
                if (m.version() < maxApplied) {
                    throw new IllegalStateException("V" + m.version() + " is older than the applied V" + maxApplied
                            + " (out of order)");
                }
                pending.add(m);
            }
        }
        return pending;
    }

    /** One migration statement; an {@code ALTER TABLE ... ADD} adds only the columns that are missing (re-runnable). */
    private void apply(String cql) {
        Optional<CqlMigration.AddColumns> add = CqlMigration.AddColumns.parse(cql);
        if (add.isEmpty()) {
            execute(cql);
            return;
        }
        Set<String> existing = new HashSet<>();
        for (Row row : session.execute(SimpleStatement.newInstance("SELECT column_name FROM system_schema.columns "
                + "WHERE keyspace_name = ? AND table_name = ?", add.get().keyspace(), add.get().table()))) {
            existing.add(row.getString("column_name"));
        }
        Set<String> missing = new LinkedHashSet<>(add.get().columns().keySet());
        missing.removeAll(existing);
        if (missing.isEmpty()) {
            log.info("{}.{} already has {}; nothing to add", add.get().keyspace(), add.get().table(), add.get().columns().keySet());
            return;
        }
        execute(add.get().statementFor(missing));
    }

    private void execute(String cql) {
        ResultSet rs = session.execute(cql);
        // The driver waits for every node to report the same schema version after DDL (up to its timeout).
        // Without agreement, the next statement could reach a node that does not know the new table yet.
        if (!rs.getExecutionInfo().isSchemaInAgreement()) {
            throw new IllegalStateException("schema agreement not reached after: " + cql);
        }
    }

    /** Loads every {@code V<n>__*.cql} from a Spring resource pattern. */
    public static List<CqlMigration> load(String locationPattern, String keyspace) {
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver().getResources(locationPattern);
            List<CqlMigration> migrations = new ArrayList<>();
            for (Resource r : resources) {
                migrations.add(CqlMigration.parse(r.getFilename(), r.getContentAsString(StandardCharsets.UTF_8), keyspace));
            }
            return migrations;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read CQL migrations from " + locationPattern, e);
        }
    }
}
