package com.platform1.discount.refresh.plan;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * refresh.cycles and refresh.shards: saves a plan in ONE transaction (a cycle never exists with half its shards), and
 * checks, before and after the insert, that the shards cover the key space with no gap and no overlap.
 */
public final class PlanStore {

    private final DataSource dataSource;

    public PlanStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** A WRITE cycle over the whole key space. @return the new cycle_id */
    public long save(PlanStrategy strategy, double target, CostModel model, UserCostReader.Totals totals,
                     List<ShardSpec> shards) {
        return save(strategy, target, model, totals, shards, KeyRange.ALL, false);
    }

    /**
     * @param range  the slice the shards tile ({@link KeyRange#ALL}: every key)
     * @param dryRun a DRY_RUN cycle computes and compares but writes no entitlement (refresh V6)
     * @return the new cycle_id
     */
    public long save(PlanStrategy strategy, double target, CostModel model, UserCostReader.Totals totals,
                     List<ShardSpec> shards, KeyRange range, boolean dryRun) {
        requireContiguous(shards, range);
        double estimate = shards.stream().mapToDouble(ShardSpec::estCostMicros).sum();
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                long cycleId;
                try (PreparedStatement s = c.prepareStatement("INSERT INTO refresh.cycles (strategy, target, "
                        + "cost_model_id, users, orders, est_cost_us, mode, from_key, to_key) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING cycle_id")) {
                    s.setString(1, strategy.name());
                    s.setDouble(2, target);
                    s.setLong(3, model.modelId());
                    s.setLong(4, totals.users());
                    s.setLong(5, totals.orders());
                    s.setDouble(6, estimate);
                    s.setString(7, dryRun ? "DRY_RUN" : "WRITE");
                    s.setString(8, range.from());
                    s.setString(9, range.to());
                    try (ResultSet rs = s.executeQuery()) {
                        rs.next();
                        cycleId = rs.getLong(1);
                    }
                }
                try (PreparedStatement s = c.prepareStatement("INSERT INTO refresh.shards (cycle_id, shard_no, "
                        + "start_key, end_key, users, orders, est_cost_us) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                    for (ShardSpec shard : shards) {
                        s.setLong(1, cycleId);
                        s.setInt(2, shard.shardNo());
                        s.setString(3, shard.startKey());
                        s.setString(4, shard.endKey());
                        s.setLong(5, shard.users());
                        s.setLong(6, shard.orders());
                        s.setDouble(7, shard.estCostMicros());
                        s.addBatch();
                    }
                    s.executeBatch();
                }
                requireContiguousInDatabase(c, cycleId, shards.size(), range);
                c.commit();
                return cycleId;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("saving the plan failed: " + e.getMessage(), e);
        }
    }

    public List<ShardSpec> shards(long cycleId) {
        List<ShardSpec> shards = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT shard_no, start_key, end_key, users, orders, est_cost_us FROM refresh.shards "
                        + "WHERE cycle_id = ? ORDER BY shard_no")) {
            s.setLong(1, cycleId);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    shards.add(new ShardSpec(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                            rs.getLong(5), rs.getDouble(6)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("loading the plan failed: " + e.getMessage(), e);
        }
        return List.copyOf(shards);
    }

    public void recordMeasurement(long cycleId, int shardNo, long millis, long users, long orders) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "UPDATE refresh.shards SET measured_ms = ?, measured_users = ?, measured_orders = ? "
                        + "WHERE cycle_id = ? AND shard_no = ?")) {
            s.setLong(1, millis);
            s.setLong(2, users);
            s.setLong(3, orders);
            s.setLong(4, cycleId);
            s.setInt(5, shardNo);
            if (s.executeUpdate() != 1) {
                throw new IllegalStateException("no shard " + shardNo + " in cycle " + cycleId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("recording the measurement failed: " + e.getMessage(), e);
        }
    }

    static void requireContiguous(List<ShardSpec> shards) {
        requireContiguous(shards, KeyRange.ALL);
    }

    /** In Java, by equality only: the boundaries came from the database, so their ORDER is the database's business. */
    static void requireContiguous(List<ShardSpec> shards, KeyRange range) {
        if (shards.isEmpty() || !Objects.equals(shards.get(0).startKey(), range.from())
                || !Objects.equals(shards.get(shards.size() - 1).endKey(), range.to())) {
            throw new IllegalArgumentException("a plan must start at the range's start and end at its end " + range);
        }
        for (int i = 0; i < shards.size(); i++) {
            ShardSpec s = shards.get(i);
            if (s.shardNo() != i + 1) {
                throw new IllegalArgumentException("shard " + (i + 1) + " is numbered " + s.shardNo());
            }
            if (i > 0 && (s.startKey() == null || !Objects.equals(s.startKey(), shards.get(i - 1).endKey()))) {
                throw new IllegalArgumentException("gap or overlap between shards " + i + " and " + (i + 1));
            }
        }
    }

    /** In the database, in its collation: every shard ends where the next one starts, and each range is non-empty. */
    private static void requireContiguousInDatabase(Connection c, long cycleId, int expected, KeyRange range)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT count(*),
                       count(*) FILTER (WHERE shard_no > 1 AND start_key IS DISTINCT FROM previous_end),
                       count(*) FILTER (WHERE end_key IS NULL)
                FROM (SELECT shard_no, start_key, end_key,
                             lag(end_key) OVER (ORDER BY shard_no) AS previous_end
                      FROM refresh.shards WHERE cycle_id = ?) t""")) {
            s.setLong(1, cycleId);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                if (rs.getLong(1) != expected || rs.getLong(2) != 0 || rs.getLong(3) != (range.to() == null ? 1 : 0)) {
                    throw new IllegalStateException("plan " + cycleId + " is not contiguous in the database: "
                            + rs.getLong(1) + " shards, " + rs.getLong(2) + " gaps, " + rs.getLong(3) + " open ends");
                }
            }
        }
    }
}
