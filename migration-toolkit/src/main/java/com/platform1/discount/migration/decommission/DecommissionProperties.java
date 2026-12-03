package com.platform1.discount.migration.decommission;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code decommission.*} (defaults in application.yml).
 *
 * @param snapshotDir where {@code decommission-snapshot} writes the snapshot files (and where restore and purge find
 *                    them: the path recorded in {@code old_store_snapshots.location})
 * @param snapshotId  the snapshot a destructive command acts on, named explicitly ({@code decommission-delete},
 *                    {@code decommission-purge}); 0 = not given
 */
@ConfigurationProperties("decommission")
public record DecommissionProperties(Path snapshotDir, long snapshotId) {

    public DecommissionProperties {
        if (snapshotDir == null) {
            throw new IllegalArgumentException("decommission.snapshot-dir is required");
        }
        if (snapshotId < 0) {
            throw new IllegalArgumentException("decommission.snapshot-id must be >= 0, was " + snapshotId);
        }
    }

    /** The snapshot ID a destructive command needs. */
    long requiredSnapshotId(String command) {
        if (snapshotId == 0) {
            throw new IllegalArgumentException(command + " deletes data: name the snapshot with --decommission.snapshot-id=<id>");
        }
        return snapshotId;
    }
}
