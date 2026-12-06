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

    static String read(String table, boolean bypassCache) {
        Row r = session.execute("SELECT version FROM " + KS + "." + table + " WHERE user_id = 'u1'"
                + (bypassCache ? " BYPASS CACHE" : "")).one();
        return r == null ? "no row" : "v" + r.getLong("version");
    }

    /**
     * Sweep after I3a (row 7): flushing ONLY this table before the major compaction. Recorded, not asserted, because it
     * differs between nodes: on the long-running local node the tombstone stayed on disk in 4 of 5 runs, on this fresh
     * test node it was purged (the late v3 is back with BYPASS CACHE), also with an unflushed write to another table
     * made first. Why the busy node keeps it is [UNVERIFIED]. The deterministic case is the next test.
     */
    @Test
    void flushingOnlyTheTableRecordsWhetherTheTombstoneSurvives() throws Exception {
        table("purged", "gc_grace_seconds = 0 AND tombstone_gc = {'mode': 'timeout', 'propagation_delay_in_seconds': '0'}");
        write("purged", 5);
        session.execute("DELETE FROM " + KS + ".purged USING TIMESTAMP 6 WHERE user_id = 'u1'");
        Thread.sleep(2_000);          // deletion times have second resolution
        flushAndCompact("purged");    // this table only
        write("purged", 3);
        String onDisk = read("purged", true);
        result("gc_grace_seconds=0, propagation_delay=0, table flushed only: v5, DELETE @6, compaction, late write v3 @3"
                + " -> " + onDisk + " with BYPASS CACHE" + ("v3".equals(onDisk) ? " (purged: resurrected on disk)"
                : " (the tombstone was kept on disk)"));
        assertThat(onDisk).isIn("v3", "no row");
    }

    /**
     * The textbook resurrection, and the row cache that hides it. Once EVERY table is flushed (no commit-log segment
     * holds v5 any more), the major compaction purges the tombstone and the late older write is back on disk: the
     * deleted row is resurrected. A normal read still says "no row", because ScyllaDB's row cache kept the purged
     * tombstone; the resurrection shows when the cache entry goes (a restart, an eviction). The first sweep read
     * through the cache and wrongly concluded the commit-log explanation did not hold.
     */
    @Test
    void onceNothingInTheCommitLogNeedsItTheTombstoneIsPurgedAndOnlyTheCacheHidesTheResurrection() throws Exception {
        table("purged2", "gc_grace_seconds = 0 AND tombstone_gc = {'mode': 'timeout', 'propagation_delay_in_seconds': '0'}");
        write("purged2", 5);
        session.execute("DELETE FROM " + KS + ".purged2 USING TIMESTAMP 6 WHERE user_id = 'u1'");
        assertThat(scylla.execInContainer("nodetool", "flush").getExitCode()).isZero();   // every table
        Thread.sleep(2_000);
        flushAndCompact("purged2");
        write("purged2", 3);
        String onDisk = read("purged2", true);
        String throughCache = read("purged2", false);
        result("gc_grace_seconds=0, propagation_delay=0, every table flushed: v5, DELETE @6, compaction, late write v3 @3"
                + " -> " + onDisk + " with BYPASS CACHE (RESURRECTED), " + throughCache + " through the row cache");
        assertThat(onDisk).isEqualTo("v3");
        assertThat(throughCache).isEqualTo("no row");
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
