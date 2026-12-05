package com.platform1.discount.refresh.process;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Runs first inside every write-batch transaction of a range, before the upserts, and throws to stop the range: the
 * batch is then rolled back. The worker's guard renews its lease and writes the checkpoint (Phases 3 and 4): a batch
 * commits only while its worker holds the shard, and the checkpoint commits with exactly the batch it describes.
 */
@FunctionalInterface
public interface BatchGuard {

    /** No extra check (calibration, measure-plan). */
    BatchGuard NONE = (c, lastKey) -> { };

    /** @param lastKey the last (highest) user of this batch: once it commits, the range is written up to here */
    void check(Connection c, String lastKey) throws SQLException;

    /**
     * What a batch calls (I3a Phase 8): also tells the guard how many rows the batch changes (in a dry run: would
     * change), so a worker can count them in the same transaction as its checkpoint. By default the count is ignored.
     */
    default void check(Connection c, String lastKey, long changedRows) throws SQLException {
        check(c, lastKey);
    }
}
