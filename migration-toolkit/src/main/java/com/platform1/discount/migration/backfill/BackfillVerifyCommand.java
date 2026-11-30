package com.platform1.discount.migration.backfill;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.platform1.discount.migration.ToolkitCommand;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.scylla.ScyllaProperties;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * {@code backfill-verify}: after a backfill on a QUIET source, are the stores equal? Row counts on both sides, plus a
 * random sample of PostgreSQL rows ({@code TABLESAMPLE BERNOULLI}) looked up in ScyllaDB, with updated_at compared at
 * CQL precision. Exit 0 only if the counts match and no sampled row is missing or different. A first check, not the
 * parity checker: Phase 5 adds the continuous sampling, the full scan and the mismatch classes.
 */
@Component
public class BackfillVerifyCommand implements ToolkitCommand {

    private static final Logger log = LoggerFactory.getLogger(BackfillVerifyCommand.class);
    private static final int REPORTED_MISMATCHES = 10;

    private final BackfillProperties properties;
    private final ScyllaProperties scylla;
    private final DataSource dataSource;
    private final ObjectProvider<CqlSession> session;

    public BackfillVerifyCommand(BackfillProperties properties, ScyllaProperties scylla, DataSource dataSource,
                                 ObjectProvider<CqlSession> session) {
        this.properties = properties;
        this.scylla = scylla;
        this.dataSource = dataSource;
        this.session = session;
    }

    @Override
    public String name() {
        return "backfill-verify";
    }

    @Override
    public String description() {
        return "compare row counts and a random sample between PostgreSQL and ScyllaDB (quiet source only)";
    }

    @Override
    public int run() {
        CqlSession cql = session.getObject();
        ScyllaEntitlementStore target = new ScyllaEntitlementStore(cql, scylla.keyspace());
        long sourceCount = sourceCount();
        long targetCount = cql.execute(SimpleStatement.newInstance("SELECT count(*) FROM " + scylla.keyspace() + ".entitlements")
                .setTimeout(Duration.ofMinutes(5))).one().getLong(0);
        long sampled = 0;
        long missing = 0;
        long different = 0;
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT user_id, first_order_eligible, repeat_tier, version, updated_at FROM entitlements TABLESAMPLE BERNOULLI (?)")) {
            s.setDouble(1, properties.sampleShare() * 100);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    EntitlementRow expected = new EntitlementRow(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getLong(4),
                            ScyllaEntitlementStore.toCqlPrecision(rs.getObject(5, OffsetDateTime.class).toInstant()));
                    Optional<EntitlementRow> actual = target.find(expected.userId());
                    sampled++;
                    if (actual.isEmpty()) {
                        missing++;
                        report("missing in ScyllaDB", expected, null, missing + different);
                    } else if (!actual.get().equals(expected)) {
                        different++;
                        report("different", expected, actual.get(), missing + different);
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("sampling PostgreSQL failed: " + e.getMessage(), e);
        }
        boolean ok = sourceCount == targetCount && missing == 0 && different == 0;
        log.info("RESULT backfill-verify sourceRows={} targetRows={} sampled={} missing={} different={} verdict={}",
                sourceCount, targetCount, sampled, missing, different, ok ? "EQUAL" : "NOT EQUAL");
        return ok ? OK : FAILED;
    }

    private long sourceCount() {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement("SELECT count(*) FROM entitlements");
             ResultSet rs = s.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("counting PostgreSQL rows failed: " + e.getMessage(), e);
        }
    }

    private static void report(String kind, EntitlementRow expected, EntitlementRow actual, long n) {
        if (n <= REPORTED_MISMATCHES) {
            log.warn("{}: postgres={} scylla={}", kind, expected, actual);
        }
    }
}
