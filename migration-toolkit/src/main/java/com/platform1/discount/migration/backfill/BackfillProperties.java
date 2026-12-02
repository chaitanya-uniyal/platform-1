package com.platform1.discount.migration.backfill;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code backfill.*} (defaults in application.yml).
 *
 * @param rowsPerSecond  rate limit on rows READ from PostgreSQL, to protect the live source
 * @param restart        delete the job's checkpoint and copy everything again (safe: writes are idempotent)
 * @param sampleShare    backfill-verify: share of PostgreSQL rows compared with ScyllaDB (0.001 = 0.1%)
 * @param durabilityWindow how old a checkpointed position must be before a resume trusts it: the store's commit-log
 *                       sync period plus a margin (I2 Phase 8; see BackfillJob)
 */
@ConfigurationProperties("backfill")
public record BackfillProperties(
        String jobId,
        int pageSize,
        double rowsPerSecond,
        int maxAttempts,
        Duration retryBackoff,
        int progressEveryPages,
        int queryTimeoutSeconds,
        boolean restart,
        double sampleShare,
        Duration durabilityWindow) {

    public BackfillJob.Settings settings() {
        return new BackfillJob.Settings(jobId, pageSize, maxAttempts, retryBackoff, progressEveryPages, durabilityWindow);
    }
}
