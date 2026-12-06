package com.platform1.discount.support;

import com.platform1.discount.dualwrite.WriteStrategy;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves the migration's two switches (the write strategy and the {@code new-store-reads} percentage) the way an
 * operator must since V12: only through states where every store that serves reads is written, and raising the
 * percentage only after a parity-scan PASS. Tests use it instead of raw UPDATEs, which the guards now refuse.
 */
public final class MigrationSteps {

    private final JdbcClient jdbc;

    public MigrationSteps(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public WriteStrategy strategy() {
        return WriteStrategy.valueOf(jdbc.sql("SELECT setting_value FROM migration_settings "
                + "WHERE setting_key = 'entitlement-write-strategy'").query(String.class).single());
    }

    public int readPct() {
        return jdbc.sql("SELECT coalesce(max(rollout_pct), 0) FROM feature_flags WHERE flag_key = 'new-store-reads'")
                .query(Integer.class).single();
    }

    /** A raw strategy change: the guard decides. */
    public void setStrategy(WriteStrategy s) {
        jdbc.sql("UPDATE migration_settings SET setting_value = :v, updated_at = now() "
                + "WHERE setting_key = 'entitlement-write-strategy'").param("v", s.name()).update();
    }

    /** A raw read-cutover change: the guard decides. */
    public void setReads(int pct, boolean shadow) {
        jdbc.sql("UPDATE feature_flags SET rollout_pct = :p, shadow = :s, updated_at = now() WHERE flag_key = 'new-store-reads'")
                .param("p", pct).param("s", shadow).update();
    }

    /** A scan of the keyspace the gate is for (V17 refuses a PASS of any other). */
    static final String GATE_KEYSPACE = "(SELECT setting_value FROM migration_settings WHERE setting_key = 'parity-gate-keyspace')";

    public void recordScan(String verdict, Instant finishedAt) {
        long mismatches = verdict.equals("PASS") ? 0 : 1;
        jdbc.sql("INSERT INTO parity_scan_runs (started_at, finished_at, verdict, keys_old, keys_new, mismatches, unchecked, "
                        + "keyspace, report) VALUES (:s, :f, :v, 0, 0, :m, 0, " + GATE_KEYSPACE + ", 'test')")
                .param("s", OffsetDateTime.ofInstant(finishedAt.minusSeconds(1), ZoneOffset.UTC))
                .param("f", OffsetDateTime.ofInstant(finishedAt, ZoneOffset.UTC))
                .param("v", verdict).param("m", mismatches).update();
    }

    /**
     * A scan that started {@code startedAgo} before the database's {@code now()} and finished at it. The guards compare
     * with the database's clock, so a test about "a scan that started after X" must use that clock too (a JVM
     * {@code Instant.now()} minus a margin can land before a timestamp the previous statement took).
     */
    public void recordScanAtDatabaseTime(String verdict, Duration startedAgo) {
        jdbc.sql("INSERT INTO parity_scan_runs (started_at, finished_at, verdict, keys_old, keys_new, mismatches, unchecked, "
                        + "keyspace, report) VALUES (now() - make_interval(secs => :ago), now(), :v, 0, 0, :m, 0, " + GATE_KEYSPACE
                        + ", 'test')")
                .param("ago", startedAgo.toNanos() / 1e9).param("v", verdict).param("m", verdict.equals("PASS") ? 0 : 1).update();
    }

    /**
     * Moves to (strategy, pct) through allowed states: first a strategy that writes both stores, then the percentage
     * (after a PASS if it rises, or if PostgreSQL missed writes under NEW_ONLY, V14), then the target strategy
     * (NEW_ONLY through {@link #flipThenStopWritingOld()}).
     */
    public void moveTo(WriteStrategy target, int pct, boolean shadow) {
        WriteStrategy now = strategy();
        if (now == WriteStrategy.OLD_ONLY) {
            setStrategy(WriteStrategy.DUAL_OLD_PRIMARY);
        } else if (now == WriteStrategy.NEW_ONLY) {
            setStrategy(WriteStrategy.DUAL_NEW_PRIMARY);
        }
        if (oldStoreBehind()) {
            setPropagation("0 seconds");   // V15: a test cannot wait the shipped 30 s; reset() puts it back
        }
        if (pct > readPct() || oldStoreBehind()) {
            recordScanAtDatabaseTime("PASS", Duration.ZERO);
        }
        setReads(pct, shadow);
        if (target == WriteStrategy.NEW_ONLY) {
            flipThenStopWritingOld();
        } else {
            setStrategy(target);
        }
    }

    /**
     * Plan step 7 the way V14 allows it: DUAL_NEW_PRIMARY, held for {@code flip-safety-window}, a PASS that started
     * after the flip, then NEW_ONLY.
     */
    public void flipThenStopWritingOld() {
        if (strategy() != WriteStrategy.DUAL_NEW_PRIMARY) {
            setStrategy(WriteStrategy.DUAL_NEW_PRIMARY);
        }
        readyForNewOnly();
        setStrategy(WriteStrategy.NEW_ONLY);
    }

    /**
     * At DUAL_NEW_PRIMARY: shortens {@code flip-safety-window} to 1 ms (a test cannot wait the shipped 24 hours; the
     * window is only checked when NEW_ONLY is set, and {@link #reset()} puts the shipped value back), lets it pass and
     * records a PASS. NEW_ONLY is allowed next.
     */
    public void readyForNewOnly() {
        setWindow("1 millisecond");
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        recordScanAtDatabaseTime("PASS", Duration.ZERO);
    }

    public String propagation() {
        return jdbc.sql("SELECT setting_value FROM migration_settings WHERE setting_key = 'switch-propagation'")
                .query(String.class).single();
    }

    public void setPropagation(String interval) {
        jdbc.sql("UPDATE migration_settings SET setting_value = :v WHERE setting_key = 'switch-propagation'").param("v", interval).update();
    }

    public void setWindow(String interval) {
        jdbc.sql("UPDATE migration_settings SET setting_value = :v WHERE setting_key = 'flip-safety-window'").param("v", interval).update();
    }

    /** True while PostgreSQL has missed writes made under NEW_ONLY and no PASS has proved it caught up (V14). */
    public boolean oldStoreBehind() {
        return jdbc.sql("SELECT behind_since IS NOT NULL FROM old_store_state").query(Boolean.class).single();
    }

    public String cacheWrites() {
        return jdbc.sql("SELECT setting_value FROM migration_settings WHERE setting_key = 'cache-writes'").query(String.class).single();
    }

    /** A raw cache-writes change (Phase 7, V13): the guard decides. */
    public void setCacheWrites(String writes) {
        jdbc.sql("UPDATE migration_settings SET setting_value = :v, updated_at = now() WHERE setting_key = 'cache-writes'")
                .param("v", writes).update();
    }

    /** A raw cache-dragonfly-reads change: the guard decides. */
    public void setCacheReads(int pct) {
        jdbc.sql("UPDATE feature_flags SET rollout_pct = :p, updated_at = now() WHERE flag_key = 'cache-dragonfly-reads'")
                .param("p", pct).update();
    }

    /**
     * Enters cache-writes BOTH stating, in the same transaction, that the tier it starts writing is fresh (V13):
     * {@code replica} or {@code flushed}. Already BOTH: just sets it again (the guard only asks on entry).
     */
    public void enterBoth(TransactionTemplate tx, String targetFresh) {
        tx.executeWithoutResult(s -> {
            jdbc.sql("SELECT set_config('cache.target_fresh', :f, true)").param("f", targetFresh).query().singleRow();
            setCacheWrites("BOTH");
        });
    }

    /**
     * Moves the cache switches through allowed states: BOTH first (stating 'flushed': the caller empties the tier it
     * enters, or it is new), then the read percentage, then the target writes.
     */
    public void moveCache(TransactionTemplate tx, String writes, int pct) {
        enterBoth(tx, "flushed");
        setCacheReads(pct);
        setCacheWrites(writes);
    }

    /** The state before the migration: OLD_ONLY, nobody reads ScyllaDB, no shadow. */
    public void reset() {
        moveTo(WriteStrategy.OLD_ONLY, 0, false);
        setWindow(SHIPPED_WINDOW);
        setPropagation(SHIPPED_PROPAGATION);
    }

    /** {@code switch-propagation} as V15 ships it. */
    public static final String SHIPPED_PROPAGATION = "30 seconds";

    /** {@code flip-safety-window} as V14 ships it. */
    public static final String SHIPPED_WINDOW = "24 hours";
}
