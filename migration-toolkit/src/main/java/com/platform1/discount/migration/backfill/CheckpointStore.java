package com.platform1.discount.migration.backfill;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import java.time.Clock;
import java.util.Optional;

/**
 * Backfill checkpoints in ScyllaDB ({@code backfill_checkpoint}, V2). Every write is a compare-and-set on
 * {@code owner} (a lightweight transaction), which gives fencing: when another run claims the job, this run's next
 * {@link #save} is rejected and it stops, instead of two runs overwriting each other's progress.
 */
public final class CheckpointStore {

    public enum Status { RUNNING, DONE }

    /** A position in the copy: everything up to {@code key} (keyset order), {@code rows} rows in {@code pages} pages. */
    public record Position(String key, long rows, long pages) {
        public static final Position START = new Position(SourcePager.START, 0, 0);
    }

    /**
     * @param lastKey    progress: the last page whose writes were acknowledged
     * @param safe       where a resume starts: a checkpointed position older than the durability window, whose writes
     *                   the store has synced to disk (V3; a pre-V3 row has none and resumes from {@code lastKey})
     */
    public record Checkpoint(String jobId, String owner, String lastKey, long rowsCopied, long pages, Status status,
                             Position safe) {
        public Position last() {
            return new Position(lastKey, rowsCopied, pages);
        }

        public Position resumeFrom() {
            return safe == null ? last() : safe;
        }
    }

    private final CqlSession session;
    private final Clock clock;
    private final PreparedStatement select;
    private final PreparedStatement insertIfAbsent;
    private final PreparedStatement takeOver;
    private final PreparedStatement save;
    private final PreparedStatement delete;

    public CheckpointStore(CqlSession session, String keyspace, Clock clock) {
        this.session = session;
        this.clock = clock;
        String t = keyspace + ".backfill_checkpoint";
        select = session.prepare("SELECT job_id, owner, last_key, rows_copied, pages, status, safe_key, safe_rows_copied, "
                + "safe_pages FROM " + t + " WHERE job_id = ?");
        insertIfAbsent = session.prepare("INSERT INTO " + t + " (job_id, owner, last_key, rows_copied, pages, status, safe_key, "
                + "safe_rows_copied, safe_pages, updated_at) VALUES (?, ?, ?, 0, 0, 'RUNNING', ?, 0, 0, ?) IF NOT EXISTS");
        takeOver = session.prepare("UPDATE " + t + " SET owner = ?, updated_at = ? WHERE job_id = ? IF owner = ?");
        save = session.prepare("UPDATE " + t + " SET last_key = ?, rows_copied = ?, pages = ?, status = ?, safe_key = ?, "
                + "safe_rows_copied = ?, safe_pages = ?, updated_at = ? WHERE job_id = ? IF owner = ?");
        // IF EXISTS: a lightweight transaction like every other write here. A plain DELETE gets a normal timestamp,
        // an LWT write a Paxos ballot timestamp that can be older: the next INSERT IF NOT EXISTS then "applied" but
        // stayed hidden behind the delete's tombstone (found by BackfillJobIT; HANDBOOK, I2 Phase 3, Errors).
        // Rule: never mix LWT and non-LWT writes on the same row.
        delete = session.prepare("DELETE FROM " + t + " WHERE job_id = ? IF EXISTS");
    }

    public Optional<Checkpoint> load(String jobId) {
        Row r = session.execute(select.bind(jobId)).one();
        if (r == null) {
            return Optional.empty();
        }
        Position safe = r.isNull("safe_key") ? null
                : new Position(r.getString("safe_key"), r.getLong("safe_rows_copied"), r.getLong("safe_pages"));
        return Optional.of(new Checkpoint(r.getString("job_id"), r.getString("owner"), r.getString("last_key"),
                r.getLong("rows_copied"), r.getLong("pages"), Status.valueOf(r.getString("status")), safe));
    }

    /**
     * Makes {@code runId} the owner: a new job starts at {@link SourcePager#START}; an existing one is taken over from its
     * previous owner (crashed or alive: an alive one is fenced at its next save). If two runs claim at once, one loses.
     *
     * @throws BackfillRefusedException if another run changed the owner between our read and our claim
     */
    public Checkpoint claim(String jobId, String runId) {
        Optional<Checkpoint> current = load(jobId);
        ResultSet rs = current.isEmpty()
                ? session.execute(insertIfAbsent.bind(jobId, runId, SourcePager.START, SourcePager.START, clock.instant()))
                : session.execute(takeOver.bind(runId, clock.instant(), jobId, current.get().owner()));
        if (!rs.wasApplied()) {
            throw new BackfillRefusedException("job " + jobId + " was claimed by another run at the same moment");
        }
        return load(jobId).orElseThrow();
    }

    /** @throws BackfillRefusedException if another run took the job over (this run has been fenced) */
    public void save(String jobId, String runId, Position last, Position safe, Status status) {
        ResultSet rs = session.execute(save.bind(last.key(), last.rows(), last.pages(), status.name(), safe.key(), safe.rows(),
                safe.pages(), clock.instant(), jobId, runId));
        if (!rs.wasApplied()) {
            throw new BackfillRefusedException("job " + jobId + " is now owned by " + rs.one().getString("owner")
                    + "; this run (" + runId + ") stops without saving");
        }
    }

    public void delete(String jobId) {
        session.execute(delete.bind(jobId));
    }
}
