package com.platform1.discount.refresh.process;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Runs first inside every write-batch transaction of a range, before the upserts, and throws to stop the range: the
 * batch is then rolled back. The worker's lease check is one (Phase 3): a batch commits only while its worker still
 * holds the shard's lease, so a worker that lost the lease cannot commit anything after the takeover.
 */
@FunctionalInterface
public interface BatchGuard {

    /** No extra check (calibration, measure-plan). */
    BatchGuard NONE = c -> { };

    void check(Connection c) throws SQLException;
}
