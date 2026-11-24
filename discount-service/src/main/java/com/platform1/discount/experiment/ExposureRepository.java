package com.platform1.discount.experiment;

import java.sql.Timestamp;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code ON CONFLICT DO NOTHING} on the primary key (user_id, experiment_id) is the real deduplication: it holds across
 * instances, restarts and races. The first exposure wins; a later one for the same pair is a no-op (0 rows).
 *
 * <p>Uses its own JdbcTemplate with a query timeout ({@code experiments.exposure.write-timeout}): a slow or locked
 * database makes a batch fail after the timeout instead of holding the single writer thread indefinitely. (The
 * timeout is enforced by a cancel request from the driver; a silent network partition is covered only by the
 * datasource's {@code socketTimeout}.)
 */
@Repository
public class ExposureRepository {

    private static final String INSERT = "INSERT INTO exposure_log (user_id, experiment_id, variant, ts) "
            + "VALUES (?, ?, ?, ?) ON CONFLICT (user_id, experiment_id) DO NOTHING";

    private final JdbcTemplate jdbc;

    @Autowired
    public ExposureRepository(DataSource dataSource, ExperimentProperties properties) {
        this(dataSource, properties.exposure().writeTimeout().toSeconds());
    }

    ExposureRepository(DataSource dataSource, long timeoutSeconds) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(Math.toIntExact(timeoutSeconds));
    }

    /** @return rows actually inserted (duplicates count 0) */
    public int insertIgnoringDuplicates(List<Exposure> batch) {
        int[] counts = jdbc.batchUpdate(INSERT, batch.stream().map(ExposureRepository::args).toList());
        int inserted = 0;
        for (int c : counts) {
            inserted += Math.max(c, 0);   // SUCCESS_NO_INFO (-2) is not expected without reWriteBatchedInserts
        }
        return inserted;
    }

    private static Object[] args(Exposure e) {
        return new Object[] {e.userId(), e.experimentId(), e.variant(), Timestamp.from(e.ts())};
    }
}
