package com.platform1.discount.refresh.plan;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.Function;
import javax.sql.DataSource;

/**
 * Reads the users of the order history with their order counts, in the database's key order. Both queries aggregate
 * the primary-key index in order (a GroupAggregate), so the stream needs memory per row, not per table. Limited to a
 * {@link KeyRange} for a slice (I3a Phase 8).
 */
public final class UserCostReader {

    /** Users and order rows in the history (of the range). */
    public record Totals(long users, long orders) {
    }

    private static final int FETCH_SIZE = 10_000;

    private final DataSource dataSource;
    private final KeyRange range;

    public UserCostReader(DataSource dataSource) {
        this(dataSource, KeyRange.ALL);
    }

    public UserCostReader(DataSource dataSource, KeyRange range) {
        this.dataSource = dataSource;
        this.range = range;
    }

    static String streamSql(KeyRange range) {
        return "SELECT user_id, count(*) FROM refresh.order_history" + range.where() + " GROUP BY user_id ORDER BY user_id";
    }

    public Totals totals() {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT count(*), coalesce(sum(n), 0) FROM (SELECT count(*) AS n FROM refresh.order_history"
                        + range.where() + " GROUP BY user_id) t")) {
            bind(s);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return new Totals(rs.getLong(1), rs.getLong(2));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading history totals failed: " + e.getMessage(), e);
        }
    }

    /** Gives {@code consumer} every user in key order; the stream is open only while it runs. */
    public <T> T withUsers(Function<Iterator<UserCost>, T> consumer) {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);   // a cursor (fetchSize) streams only inside a transaction
            c.setReadOnly(true);
            try (PreparedStatement s = c.prepareStatement(streamSql(range))) {
                bind(s);
                s.setFetchSize(FETCH_SIZE);
                try (ResultSet rs = s.executeQuery()) {
                    T result = consumer.apply(new RowIterator(rs));
                    c.commit();
                    return result;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading per-user costs failed: " + e.getMessage(), e);
        }
    }

    private void bind(PreparedStatement s) throws SQLException {
        int i = 1;
        if (range.from() != null) {
            s.setString(i++, range.from());
        }
        if (range.to() != null) {
            s.setString(i, range.to());
        }
    }

    private static final class RowIterator implements Iterator<UserCost> {

        private final ResultSet rs;
        private Boolean hasNext;

        RowIterator(ResultSet rs) {
            this.rs = rs;
        }

        @Override
        public boolean hasNext() {
            if (hasNext == null) {
                try {
                    hasNext = rs.next();
                } catch (SQLException e) {
                    throw new IllegalStateException("reading per-user costs failed: " + e.getMessage(), e);
                }
            }
            return hasNext;
        }

        @Override
        public UserCost next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            hasNext = null;
            try {
                return new UserCost(rs.getString(1), rs.getLong(2));
            } catch (SQLException e) {
                throw new IllegalStateException("reading per-user costs failed: " + e.getMessage(), e);
            }
        }
    }
}
