package com.platform1.discount.migration.parity;

import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Records each finished parity-scan in {@code parity_scan_runs} (discount-service Flyway V12). The read cutover's
 * guard reads it: raising {@code new-store-reads} needs the latest run to be a PASS within
 * {@code parity-gate-max-age}. Times are the DATABASE's ({@code now()}), the clock the guard compares them with, so a
 * skewed clock on the machine running the scan cannot make an old PASS look recent.
 */
public final class ParityScanRuns {

    private final JdbcClient jdbc;

    public ParityScanRuns(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    /** @return the run's ID */
    public long record(ParityScan.Report report, String keyspace) {
        return jdbc.sql("""
                        INSERT INTO parity_scan_runs (started_at, finished_at, verdict, keys_old, keys_new, mismatches,
                                                      unchecked, keyspace, report)
                        VALUES (now() - make_interval(secs => :seconds), now(), :verdict, :keysOld, :keysNew, :mismatches,
                                :unchecked, :keyspace, :report)
                        RETURNING run_id""")
                .param("seconds", report.elapsed().toMillis() / 1000.0)
                .param("verdict", report.passed() ? "PASS" : "FAIL")
                .param("keysOld", report.keysOld())
                .param("keysNew", report.keysNew())
                .param("mismatches", report.mismatchesTotal())
                .param("unchecked", report.unchecked())
                .param("keyspace", keyspace)
                .param("report", report.line())
                .query(Long.class).single();
    }
}
