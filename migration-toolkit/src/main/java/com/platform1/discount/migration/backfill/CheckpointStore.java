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

    public record Checkpoint(String jobId, String owner, String lastKey, long rowsCopied, long pages, Status status) {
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
        select = session.prepare("SELECT job_id, owner, last_key, rows_copied, pages, status FROM " + t + " WHERE job_id = ?");
        insertIfAbsent = session.prepare("INSERT INTO " + t + " (job_id, owner, last_key, rows_copied, pages, status, updated_at) "
                + "VALUES (?, ?, ?, 0, 0, 'RUNNING', ?) IF NOT EXISTS");
        takeOver = session.prepare("UPDATE " + t + " SET owner = ?, updated_at = ? WHERE job_id = ? IF owner = ?");
        save = session.prepare("UPDATE " + t + " SET last_key = ?, rows_copied = ?, pages = ?, status = ?, updated_at = ? "
                + "WHERE job_id = ? IF owner = ?");
        // IF EXISTS: a lightweight transaction like every other write here. A plain DELETE gets a normal timestamp,
        // an LWT write a Paxos ballot timestamp that can be older: the next INSERT IF NOT EXISTS then "applied" but
        // stayed hidden behind the delete's tombstone (found by BackfillJobIT; HANDBOOK, I2 Phase 3, Errors).
        // Rule: never mix LWT and non-LWT writes on the same row.
        delete = session.prepare("DELETE FROM " + t + " WHERE job_id = ? IF EXISTS");
    }

    public Optional<Checkpoint> load(String jobId) {
        Row r = session.execute(select.bind(jobId)).one();
        return r == null ? Optional.empty() : Optional.of(new Checkpoint(r.getString("job_id"), r.getString("owner"),
                r.getString("last_key"), r.getLong("rows_copied"), r.getLong("pages"), Status.valueOf(r.getString("status"))));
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
                ? session.execute(insertIfAbsent.bind(jobId, runId, SourcePager.START, clock.instant()))
                : session.execute(takeOver.bind(runId, clock.instant(), jobId, current.get().owner()));
        if (!rs.wasApplied()) {
            throw new BackfillRefusedException("job " + jobId + " was claimed by another run at the same moment");
        }
        return load(jobId).orElseThrow();
    }

    /** @throws BackfillRefusedException if another run took the job over (this run has been fenced) */
    public void save(String jobId, String runId, String lastKey, long rowsCopied, long pages, Status status) {
        ResultSet rs = session.execute(save.bind(lastKey, rowsCopied, pages, status.name(), clock.instant(), jobId, runId));
        if (!rs.wasApplied()) {
            throw new BackfillRefusedException("job " + jobId + " is now owned by " + rs.one().getString("owner")
                    + "; this run (" + runId + ") stops without saving");
        }
    }

    public void delete(String jobId) {
        session.execute(delete.bind(jobId));
    }
}
