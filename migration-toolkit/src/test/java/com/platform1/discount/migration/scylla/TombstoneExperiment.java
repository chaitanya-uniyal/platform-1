package com.platform1.discount.migration.scylla;

import static org.assertj.core.api.Assertions.assertThat;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.Row;
import com.platform1.discount.migration.TestScylla;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.scylladb.ScyllaDBContainer;

/**
 * EXPERIMENT (run by name, not in {@code mvn verify}):
 * {@code mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=TombstoneExperiment} from
 * migration-toolkit/. How deletes and TTLs behave, and the resurrection a migration must avoid. RESULT lines are the
 * evidence (copied to docs/data).
 *
 * <p>Story: a row is deleted (in production: e.g. an account erasure) while a backfill that read the row EARLIER is
 * still running; the backfill then writes its older copy. Whether the deleted row comes back depends only on whether
 * the tombstone still exists when that late write lands.
 */
class TombstoneExperiment {

    static final String KS = "tomb_exp";
    static ScyllaDBContainer scylla;
    static CqlSession session;

    @BeforeAll
    static void start() {
        scylla = TestScylla.shared();
        session = TestScylla.session(scylla);
        session.execute("CREATE KEYSPACE IF NOT EXISTS " + KS
                + " WITH replication = {'class': 'NetworkTopologyStrategy', 'datacenter1': 1}");
    }

    @AfterAll
    static void stop() {
        session.close();
    }

    static void table(String name, String options) {
        session.execute("DROP TABLE IF EXISTS " + KS + "." + name);
        session.execute("CREATE TABLE " + KS + "." + name + " (user_id text PRIMARY KEY, repeat_tier text, version bigint) "
                + "WITH " + options);
    }

    static void write(String table, long version) {
        session.execute("INSERT INTO " + KS + "." + table + " (user_id, repeat_tier, version) VALUES ('u1', 'GOLD', "
                + version + ") USING TIMESTAMP " + version);
    }

    static String read(String table) {
        Row r = session.execute("SELECT version FROM " + KS + "." + table + " WHERE user_id = 'u1'").one();
        return r == null ? "no row" : "v" + r.getLong("version");
    }

    static void flushAndCompact(String table) throws Exception {
        assertThat(scylla.execInContainer("nodetool", "flush", KS, table).getExitCode()).isZero();
        assertThat(scylla.execInContainer("nodetool", "compact", KS, table).getExitCode()).isZero();
    }

    @Test
    void aTombstoneShadowsOlderWritesWhileItExists() throws Exception {
        table("kept", "gc_grace_seconds = 864000");   // the default: tombstones are kept 10 days
        write("kept", 5);
        session.execute("DELETE FROM " + KS + ".kept USING TIMESTAMP 6 WHERE user_id = 'u1'");
        String afterDelete = read("kept");
        flushAndCompact("kept");
        write("kept", 3);   // the late backfill write of an older copy
        String afterLateWrite = read("kept");
        result("gc_grace_seconds=864000: v5, DELETE @6 -> " + afterDelete + "; flush + compaction; late write v3 @3 -> "
                + afterLateWrite + ("no row".equals(afterLateWrite) ? " (the tombstone still shadows it)" : " (RESURRECTED)"));
        assertThat(afterDelete).isEqualTo("no row");
        assertThat(afterLateWrite).isEqualTo("no row");
    }

    /**
     * The textbook resurrection: once compaction purges the tombstone (allowed after gc_grace_seconds), an older write
     * that lands later is visible again. On ScyllaDB 2026.3.6 it did NOT happen in this setup: with gc_grace_seconds =
     * 0 AND propagation_delay_in_seconds = 0 (ScyllaDB adds a 1-hour delay by default) the tombstone still survived a
     * major compaction 1 s after the delete (sstable dump in the HANDBOOK). The cause is [UNVERIFIED]; a guard that keeps
     * tombstones while the commit log may still hold data they shadow is the likely one. This test records what we saw.
     */
    @Test
    void withNoGracePeriodTheTombstoneStillSurvivedCompactionHere() throws Exception {
        table("purged", "gc_grace_seconds = 0 AND tombstone_gc = {'mode': 'timeout', 'propagation_delay_in_seconds': '0'}");
        write("purged", 5);
        session.execute("DELETE FROM " + KS + ".purged USING TIMESTAMP 6 WHERE user_id = 'u1'");
        String afterDelete = read("purged");
        Thread.sleep(1_100);          // deletion times have second resolution
        flushAndCompact("purged");
        write("purged", 3);
        String afterLateWrite = read("purged");
        result("gc_grace_seconds=0, propagation_delay_in_seconds=0: v5, DELETE @6 -> " + afterDelete
                + "; flush + major compaction; late write v3 @3 -> " + afterLateWrite
                + ("v3".equals(afterLateWrite) ? " (RESURRECTED: the tombstone was purged)" : " (the tombstone survived; not resurrected)"));
        assertThat(afterDelete).isEqualTo("no row");
        assertThat(afterLateWrite).isEqualTo("no row");
    }

    /**
     * Open-issue sweep (#26), testing the hypothesis above: the tombstone is kept while the commit log may still hold
     * data it shadows. Same setup, but before compacting, about 64 MB of unrelated writes go to another table, so the
     * commit log moves on to new segments and the one holding v5 can be recycled once everything is flushed.
     */
    @Test
    void afterTheCommitLogMovesOnTheTombstoneCanBePurged() throws Exception {
        table("purged2", "gc_grace_seconds = 0 AND tombstone_gc = {'mode': 'timeout', 'propagation_delay_in_seconds': '0'}");
        session.execute("CREATE TABLE IF NOT EXISTS " + KS + ".filler (k int PRIMARY KEY, v text)");
        write("purged2", 5);
        session.execute("DELETE FROM " + KS + ".purged2 USING TIMESTAMP 6 WHERE user_id = 'u1'");
        String blob = "x".repeat(8_192);
        var insert = session.prepare("INSERT INTO " + KS + ".filler (k, v) VALUES (?, ?)");
        var pending = new java.util.ArrayList<java.util.concurrent.CompletableFuture<?>>();
        for (int k = 0; k < 8_192; k++) {                     // 8,192 x 8 kB = 64 MB, two default 32 MB segments
            pending.add(session.executeAsync(insert.bind(k, blob)).toCompletableFuture());
            if (pending.size() == 256) {
                pending.forEach(java.util.concurrent.CompletableFuture::join);
                pending.clear();
            }
        }
        pending.forEach(java.util.concurrent.CompletableFuture::join);
        assertThat(scylla.execInContainer("nodetool", "flush").getExitCode()).isZero();   // every table: segments free
        Thread.sleep(2_000);
        flushAndCompact("purged2");
        write("purged2", 3);
        String afterLateWrite = read("purged2");
        result("gc_grace_seconds=0, propagation_delay=0, commit log moved on (64 MB elsewhere, full flush): v5, DELETE @6"
                + ", compaction, late write v3 @3 -> " + afterLateWrite
                + ("v3".equals(afterLateWrite) ? " (RESURRECTED: purged once the commit log no longer held v5)"
                        : " (still not purged)"));
    }

    @Test
    void aTtlExpiresTheRowWithoutADelete() throws Exception {
        table("ttl", "gc_grace_seconds = 864000");
        session.execute("INSERT INTO " + KS + ".ttl (user_id, repeat_tier, version) VALUES ('u1', 'GOLD', 9) USING TIMESTAMP 9 AND TTL 2");
        int ttlLeft = session.execute("SELECT TTL(repeat_tier) AS t FROM " + KS + ".ttl WHERE user_id = 'u1'").one().getInt("t");
        String before = read("ttl");
        Thread.sleep(3_000);
        String after = read("ttl");
        result("INSERT v9 USING TTL 2 -> " + before + " (TTL left " + ttlLeft + " s); 3 s later -> " + after
                + " (expired cells act as tombstones until compaction after gc_grace)");
        assertThat(before).isEqualTo("v9");
        assertThat(after).isEqualTo("no row");
    }

    static void result(String line) {
        System.out.println("RESULT " + line);
    }
}
