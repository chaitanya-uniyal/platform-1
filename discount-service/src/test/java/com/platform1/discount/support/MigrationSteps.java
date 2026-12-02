package com.platform1.discount.support;

import com.platform1.discount.dualwrite.WriteStrategy;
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

    public void recordScan(String verdict, Instant finishedAt) {
        long mismatches = verdict.equals("PASS") ? 0 : 1;
        jdbc.sql("INSERT INTO parity_scan_runs (started_at, finished_at, verdict, keys_old, keys_new, mismatches, unchecked, "
                        + "keyspace, report) VALUES (:s, :f, :v, 0, 0, :m, 0, 'test', 'test')")
                .param("s", OffsetDateTime.ofInstant(finishedAt.minusSeconds(1), ZoneOffset.UTC))
                .param("f", OffsetDateTime.ofInstant(finishedAt, ZoneOffset.UTC))
                .param("v", verdict).param("m", mismatches).update();
    }

    /**
     * Moves to (strategy, pct) through allowed states: first a strategy that writes both stores, then the percentage
     * (after a PASS if it rises), then the target strategy.
     */
    public void moveTo(WriteStrategy target, int pct, boolean shadow) {
        WriteStrategy now = strategy();
        if (now == WriteStrategy.OLD_ONLY) {
            setStrategy(WriteStrategy.DUAL_OLD_PRIMARY);
        } else if (now == WriteStrategy.NEW_ONLY) {
            setStrategy(WriteStrategy.DUAL_NEW_PRIMARY);
        }
        if (pct > readPct()) {
            recordScan("PASS", Instant.now());
        }
        setReads(pct, shadow);
        setStrategy(target);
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
    }
}
