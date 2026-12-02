package com.platform1.discount.migration.scylla;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * One versioned CQL schema change, from a file named {@code V<version>__<description>.cql}.
 *
 * <p>Rules (checked here, so a bad file fails before anything runs):
 * <ul>
 *   <li>Statements end with {@code ;} at the end of a line; {@code --} lines are comments. A semicolon inside a string
 *       literal is not supported (the schema needs none).</li>
 *   <li>Every statement must be idempotent ({@code CREATE ... IF NOT EXISTS}). CQL schema changes are not
 *       transactional: a migration that dies half-way is simply run again, so each statement must be safe to repeat.
 *       {@code ALTER TABLE ks.t ADD (column type, ...)} is allowed too (I2 Phase 8): ScyllaDB has no
 *       {@code ADD IF NOT EXISTS}, so {@link CqlMigrator} adds only the columns the table does not have yet
 *       ({@link AddColumns}; simple types only).</li>
 *   <li>{@code ${keyspace}} is replaced with the configured keyspace, so the same file works in every environment.</li>
 * </ul>
 */
public record CqlMigration(int version, String description, List<String> statements, String checksum) {

    private static final Pattern FILE_NAME = Pattern.compile("V([1-9][0-9]*)__([A-Za-z0-9_]+)\\.cql");
    private static final Pattern IDEMPOTENT = Pattern.compile(
            "^(CREATE (TABLE|TYPE|INDEX|MATERIALIZED VIEW) IF NOT EXISTS|ALTER TABLE \\S+ WITH) .*", Pattern.DOTALL);

    private static final Pattern ADD_COLUMNS = Pattern.compile(
            "ALTER TABLE ([a-z][a-z0-9_]*)\\.([a-z][a-z0-9_]*) ADD \\(([a-z0-9_ ,]+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern COLUMN = Pattern.compile("([a-z][a-z0-9_]*) ([a-z]+)");

    public CqlMigration {
        statements = List.copyOf(statements);
    }

    /** {@code ALTER TABLE keyspace.table ADD (name type, ...)}, made idempotent by adding only what is missing. */
    public record AddColumns(String keyspace, String table, Map<String, String> columns) {
        public AddColumns {
            columns = Collections.unmodifiableMap(new LinkedHashMap<>(columns));
        }

        public static Optional<AddColumns> parse(String statement) {
            Matcher m = ADD_COLUMNS.matcher(statement.strip());
            if (!m.matches()) {
                return Optional.empty();
            }
            Map<String, String> columns = new LinkedHashMap<>();
            for (String def : m.group(3).split(",")) {
                Matcher c = COLUMN.matcher(def.strip().toLowerCase(Locale.ROOT));
                if (!c.matches() || columns.put(c.group(1), c.group(2)) != null) {
                    return Optional.empty();
                }
            }
            return Optional.of(new AddColumns(m.group(1).toLowerCase(Locale.ROOT), m.group(2).toLowerCase(Locale.ROOT), columns));
        }

        /** The statement that adds only {@code missing} (in declaration order). */
        public String statementFor(Set<String> missing) {
            return "ALTER TABLE " + keyspace + "." + table + " ADD (" + columns.entrySet().stream()
                    .filter(e -> missing.contains(e.getKey())).map(e -> e.getKey() + " " + e.getValue())
                    .collect(Collectors.joining(", ")) + ")";
        }
    }

    public static CqlMigration parse(String fileName, String content, String keyspace) {
        Matcher m = FILE_NAME.matcher(fileName);
        if (!m.matches()) {
            throw new IllegalArgumentException("migration file must be named V<version>__<description>.cql: " + fileName);
        }
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : content.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            current.append(current.isEmpty() ? "" : " ").append(trimmed);
            if (trimmed.endsWith(";")) {
                statements.add(current.substring(0, current.length() - 1).strip().replace("${keyspace}", keyspace));
                current.setLength(0);
            }
        }
        if (!current.isEmpty()) {
            throw new IllegalArgumentException(fileName + ": the last statement does not end with ';'");
        }
        if (statements.isEmpty()) {
            throw new IllegalArgumentException(fileName + ": no statements");
        }
        for (String statement : statements) {
            if (!IDEMPOTENT.matcher(statement.toUpperCase(Locale.ROOT)).matches() && AddColumns.parse(statement).isEmpty()) {
                throw new IllegalArgumentException(fileName + ": not idempotent (use CREATE ... IF NOT EXISTS, "
                        + "ALTER TABLE ... WITH, or ALTER TABLE ks.t ADD (column type, ...)): " + statement);
            }
        }
        // The checksum covers the file as written (before ${keyspace} is replaced), so it is the same everywhere.
        return new CqlMigration(Integer.parseInt(m.group(1)), m.group(2).replace('_', ' '), statements, sha256(content));
    }

    private static String sha256(String content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }
}
