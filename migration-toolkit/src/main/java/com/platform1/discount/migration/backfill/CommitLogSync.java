package com.platform1.discount.migration.backfill;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.Row;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * How long ScyllaDB may hold an acknowledged write only in memory: the commit-log sync period, read from the node's
 * {@code system.config} (sweep after I3a, row 37). The backfill's {@code durability-window} must be longer: a resume
 * trusts only checkpointed positions older than the window, because a crash loses at most one sync period of
 * acknowledged writes (I2 Phase 8). The two settings live in different systems, so this is checked at start-up.
 *
 * @see BackfillCommand
 */
final class CommitLogSync {

    private CommitLogSync() {
    }

    /**
     * @return the period under {@code periodic} sync, {@link Duration#ZERO} under {@code batch} (every write synced
     *         before it is acknowledged), empty if the node does not say (not ScyllaDB, or no access to system.config)
     */
    static Optional<Duration> period(CqlSession cql) {
        Map<String, String> config = new HashMap<>();
        try {
            for (Row r : cql.execute("SELECT name, value FROM system.config WHERE name IN "
                    + "('commitlog_sync', 'commitlog_sync_period_in_ms')")) {
                config.put(r.getString("name"), unquote(r.getString("value")));
            }
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        String mode = config.get("commitlog_sync");
        if ("batch".equals(mode)) {
            return Optional.of(Duration.ZERO);
        }
        String ms = config.get("commitlog_sync_period_in_ms");
        return "periodic".equals(mode) && ms != null ? Optional.of(Duration.ofMillis(Long.parseLong(ms))) : Optional.empty();
    }

    /** system.config holds JSON values: strings arrive quoted ("periodic"), numbers bare (10000). */
    static String unquote(String json) {
        return json != null && json.length() >= 2 && json.startsWith("\"") && json.endsWith("\"")
                ? json.substring(1, json.length() - 1) : json;
    }
}
