package com.platform1.discount.refresh.metrics;

import com.platform1.discount.refresh.worker.LeaseStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Locale;
import javax.sql.DataSource;

/**
 * What a work process pushes when it ends (I3a Phase 8), read from the database, so it is the CYCLE's state, whichever
 * process pushes last: the shards of this cycle by state, and the latest DONE full refresh: a WRITE cycle over the
 * whole key space (a dry run or a slice refreshes nobody or only some users, so it is not a "success" for the alerts). In Prometheus text format, the metrics of one Pushgateway group:
 * <pre>
 *   refresh_cycle_shards{state="done|leased|claimable|failed"}   this cycle
 *   refresh_cycle_id                                              this cycle
 *   refresh_cycle_last_success_cycle_id, _timestamp_seconds,      the latest DONE cycle (absent if none)
 *   refresh_cycle_last_duration_seconds                           (started_at to finished_at, database clock)
 *   refresh_cycle_interval_seconds                                refresh.metrics.cycle-interval
 * </pre>
 */
public record CycleOutcome(long cycleId, LeaseStore.Progress shards, Long lastSuccessCycleId,
                           Double lastSuccessEpochSeconds, Double lastDurationSeconds, Duration interval) {

    static final String LAST_DONE_SQL = "SELECT cycle_id, extract(epoch FROM finished_at), "
            + "extract(epoch FROM finished_at - started_at) FROM refresh.cycles "
            + "WHERE status = 'DONE' AND mode = 'WRITE' AND from_key IS NULL AND to_key IS NULL "
            + "AND finished_at IS NOT NULL AND started_at IS NOT NULL "
            + "ORDER BY finished_at DESC, cycle_id DESC LIMIT 1";

    public static CycleOutcome read(DataSource dataSource, LeaseStore leases, long cycleId, Duration interval) {
        LeaseStore.Progress shards = leases.progress(cycleId);
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(LAST_DONE_SQL);
             ResultSet rs = s.executeQuery()) {
            if (!rs.next()) {
                return new CycleOutcome(cycleId, shards, null, null, null, interval);
            }
            return new CycleOutcome(cycleId, shards, rs.getLong(1), rs.getDouble(2), rs.getDouble(3), interval);
        } catch (SQLException e) {
            throw new IllegalStateException("reading the last DONE cycle failed: " + e.getMessage(), e);
        }
    }

    /** Prometheus text exposition format (version 0.0.4), as the Pushgateway accepts it. */
    public String exposition() {
        StringBuilder b = new StringBuilder();
        b.append("# HELP refresh_cycle_shards The cycle's shards by state when a work process ended.\n")
                .append("# TYPE refresh_cycle_shards gauge\n");
        shard(b, "done", shards.completed());
        shard(b, "leased", shards.leased());
        shard(b, "claimable", shards.claimable());
        shard(b, "failed", shards.failed());
        gauge(b, "refresh_cycle_id", "The cycle the last work process ran.", cycleId);
        if (lastSuccessCycleId != null) {
            gauge(b, "refresh_cycle_last_success_cycle_id", "The latest DONE cycle.", lastSuccessCycleId);
            gauge(b, "refresh_cycle_last_success_timestamp_seconds", "When the latest DONE cycle finished (Unix time).",
                    lastSuccessEpochSeconds);
            gauge(b, "refresh_cycle_last_duration_seconds", "How long the latest DONE cycle ran.", lastDurationSeconds);
        }
        gauge(b, "refresh_cycle_interval_seconds", "How often a cycle is meant to start.", interval.toMillis() / 1_000.0);
        return b.toString();
    }

    private static void shard(StringBuilder b, String state, long value) {
        b.append("refresh_cycle_shards{state=\"").append(state).append("\"} ").append(value).append('\n');
    }

    private static void gauge(StringBuilder b, String name, String help, double value) {
        b.append("# HELP ").append(name).append(' ').append(help).append('\n')
                .append("# TYPE ").append(name).append(" gauge\n")
                .append(name).append(' ').append(String.format(Locale.ROOT, "%.3f", value)).append('\n');
    }
}
