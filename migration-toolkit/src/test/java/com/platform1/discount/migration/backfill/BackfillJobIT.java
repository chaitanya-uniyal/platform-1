package com.platform1.discount.migration.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.TestDatabase;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.backfill.CheckpointStore.Checkpoint;
import com.platform1.discount.migration.backfill.CheckpointStore.Status;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.entitlement.EntitlementWriter;
import com.platform1.discount.migration.scylla.CqlMigrator;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.migration.scylla.ScyllaProperties;
import com.platform1.discount.migration.seed.EntitlementSeeder;
import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

class BackfillJobIT {

    static final String KS = "backfill_it";
    static final int PAGE = 128;               // 5,003 rows / 128 = 39 full pages + one of 11: the last page is partial
    static PostgreSQLContainer<?> postgres;
    static DataSource source;
    static CqlSession session;
    static ScyllaEntitlementStore target;
    static CheckpointStore checkpoints;
    static int total;

    @BeforeAll
    static void start() throws Exception {
        postgres = TestDatabase.startMigrated();
        source = TestDatabase.dataSource(postgres);
        new EntitlementSeeder(source).seed(new SyntheticPopulation(new PopulationParameters(5_000, 1.0, 4.0, 0.1, 730,
                20261130L, Instant.parse("2026-11-30T00:00:00Z"))), false);
        // Other key shapes too, as in the real table (Phase 8's lt-*, a hand-made user): key order is the collation's.
        execute("INSERT INTO entitlements VALUES ('lt-1', false, 'GOLD', 11, now()), ('lt-10', true, 'NONE', 1, now()), "
                + "('u1', false, 'BRONZE', 2, now())");
        execute("ANALYZE entitlements");
        total = (int) count("SELECT count(*) FROM entitlements");
        session = TestScylla.session(TestScylla.shared());
        new CqlMigrator(session, KS, 1, TestScylla.DATACENTER)
                .migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, KS));
        target = new ScyllaEntitlementStore(session, KS);
        checkpoints = new CheckpointStore(session, KS, Clock.systemUTC());
    }

    @AfterAll
    static void stop() {
        session.close();
        postgres.stop();
    }

    @BeforeEach
    void emptyTarget() {
        session.execute("TRUNCATE " + KS + ".entitlements");
        session.execute("TRUNCATE " + KS + ".backfill_checkpoint");
    }

    static BackfillJob job(String jobId, EntitlementWriter writer, BackfillJob.PageListener listener) {
        return new BackfillJob(new SourcePager(source, 30), writer, checkpoints, new RateLimiter(1_000_000),
                new BackfillJob.Settings(jobId, PAGE, 3, Duration.ofMillis(10), 10, Duration.ZERO), listener);
    }

    /** A job whose clock is {@code clock} (nanoseconds), with a durability window. */
    static BackfillJob job(String jobId, EntitlementWriter writer, BackfillJob.PageListener listener, Duration window,
                           AtomicLong clock) {
        return new BackfillJob(new SourcePager(source, 30), writer, checkpoints, new RateLimiter(1_000_000),
                new BackfillJob.Settings(jobId, PAGE, 3, Duration.ofMillis(10), 10, window), listener, clock::get);
    }

    static BackfillJob job(String jobId, BackfillJob.PageListener listener) {
        return job(jobId, target, listener);
    }

    @Test
    void copiesEveryRowAndRecordsAnExactCount() throws Exception {
        BackfillJob.Report r = job("full", (p, rows) -> { }).run("run-1");

        assertThat(r.outcome()).isEqualTo(BackfillJob.Outcome.DONE);
        assertThat(r.rowsCopiedTotal()).isEqualTo(total);
        assertThat(r.pagesTotal()).isEqualTo((total + PAGE - 1) / PAGE);
        assertTargetEqualsSource();
        Checkpoint cp = checkpoints.load("full").orElseThrow();
        assertThat(cp.status()).isEqualTo(Status.DONE);
        assertThat(cp.rowsCopied()).isEqualTo(total);
        assertThat(job("full", (p, rows) -> { }).run("run-2").outcome()).isEqualTo(BackfillJob.Outcome.ALREADY_DONE);
    }

    @Test
    void aCrashAfterThePageWriteBeforeItsCheckpointReplaysOnlyThatPage() throws Exception {
        List<String> pageSevenKeys = new ArrayList<>();
        BackfillJob crashing = job("crash", (page, rows) -> {
            if (page == 7) {
                rows.forEach(r -> pageSevenKeys.add(r.userId()));
                throw new IllegalStateException("process killed");
            }
        });
        assertThatThrownBy(() -> crashing.run("run-1")).hasMessage("process killed");

        Checkpoint afterCrash = checkpoints.load("crash").orElseThrow();
        assertThat(afterCrash.pages()).isEqualTo(6);                    // the checkpoint is before page 7...
        assertThat(afterCrash.rowsCopied()).isEqualTo(6L * PAGE);
        assertThat(target.find(pageSevenKeys.get(0))).isPresent();      // ...although page 7 was written

        AtomicInteger firstPageAfterResume = new AtomicInteger();
        BackfillJob.Report r = job("crash", (page, rows) -> firstPageAfterResume.compareAndSet(0, (int) page)).run("run-2");

        assertThat(firstPageAfterResume.get()).isEqualTo(7);             // resumed exactly at the lost page
        assertThat(r.rowsThisRun()).isEqualTo(total - 6L * PAGE);
        assertThat(r.rowsCopiedTotal()).isEqualTo(total);              // no double count: the replay is not counted twice
        assertTargetEqualsSource();                                      // no gaps, nothing different
        long version = target.find(pageSevenKeys.get(0)).orElseThrow().version();
        assertThat(session.execute("SELECT writetime(repeat_tier) AS wt FROM " + KS + ".entitlements WHERE user_id = ?",
                pageSevenKeys.get(0)).one().getLong("wt")).isEqualTo(version);   // the replay rewrote the same cells
    }

    /**
     * I2 Phase 8, drill 1: a killed ScyllaDB lost writes it had ACKNOWLEDGED (its commit log reaches disk every 10 s)
     * while the checkpoint written after them survived, and the resume left a gap. Here the store acknowledges pages
     * 7-9 without keeping them, then the run dies after page 10. Each page takes 1 ms on the job's clock.
     */
    long[] crashAfterTheStoreLostPagesSevenToNine(String jobId, Duration window) throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger written = new AtomicInteger();
        EntitlementWriter forgetful = row -> {
            int page = written.getAndIncrement() / PAGE + 1;   // pages are written one after another
            return page >= 7 && page <= 9 ? CompletableFuture.completedFuture(null) : target.upsertAsync(row);
        };
        BackfillJob dying = job(jobId, forgetful, (page, rows) -> {
            clock.addAndGet(1_000_000);
            if (page == 10) {
                throw new IllegalStateException("ScyllaDB killed");
            }
        }, window, clock);
        assertThatThrownBy(() -> dying.run("run-1")).hasMessage("ScyllaDB killed");
        Checkpoint cp = checkpoints.load(jobId).orElseThrow();

        BackfillJob.Report r = job(jobId, target, (page, rows) -> { }, window, new AtomicLong()).run("run-2");
        assertThat(r.outcome()).isEqualTo(BackfillJob.Outcome.DONE);
        return new long[] {cp.pages(), cp.resumeFrom().pages(), r.rowsThisRun(), missingInTarget()};
    }

    @Test
    void aResumeStartsFromTheSafePointSoAcknowledgedWritesTheStoreLostAreCopiedAgain() throws Exception {
        long[] r = crashAfterTheStoreLostPagesSevenToNine("safe", Duration.ofNanos(3_500_000));   // 3.5 pages

        assertThat(r[0]).isEqualTo(9);                       // the checkpoint survived at page 9 ...
        assertThat(r[1]).isEqualTo(5);                       // ... but the resume trusted only page 5 (9 - 3.5 ms)
        assertThat(r[2]).isEqualTo(total - 5L * PAGE);       // pages 6-9 copied again
        assertThat(r[3]).isZero();
        assertTargetEqualsSource();
    }

    @Test
    void withoutADurabilityWindowTheSameLossLeavesAGap() throws Exception {
        long[] r = crashAfterTheStoreLostPagesSevenToNine("unsafe", Duration.ZERO);   // the behaviour before Phase 8

        assertThat(r[1]).isEqualTo(9);                       // resumed after page 9
        assertThat(r[3]).isEqualTo(3L * PAGE);               // pages 7-9 never reach the target
    }

    @Test
    void aCheckpointWrittenBeforeV3HasNoSafePointAndResumesFromItsLastKey() throws Exception {
        BackfillJob[] holder = new BackfillJob[1];
        holder[0] = job("legacy", (page, rows) -> {
            if (page == 3) {
                holder[0].requestStop();
            }
        });
        holder[0].run("run-1");
        // As a row written by the Phase 3 toolkit: no safe columns. IF EXISTS: this row is only ever written with LWTs.
        session.execute("UPDATE " + KS + ".backfill_checkpoint SET safe_key = null, safe_rows_copied = null, safe_pages = null "
                + "WHERE job_id = 'legacy' IF EXISTS");
        assertThat(checkpoints.load("legacy").orElseThrow().safe()).isNull();

        AtomicInteger firstPage = new AtomicInteger();
        job("legacy", (page, rows) -> firstPage.compareAndSet(0, (int) page)).run("run-2");

        assertThat(firstPage.get()).isEqualTo(4);
        assertTargetEqualsSource();
    }

    @Test
    void aRunStoppedAfterTheLastPageFinishesWithoutCopyingAnything() throws Exception {
        int pages = (total + PAGE - 1) / PAGE;
        BackfillJob[] holder = new BackfillJob[1];
        holder[0] = job("at-end", (page, rows) -> {
            if (page == pages) {
                holder[0].requestStop();
            }
        });
        assertThat(holder[0].run("run-1").outcome()).isEqualTo(BackfillJob.Outcome.STOPPED);

        BackfillJob.Report done = job("at-end", (p, rows) -> { }).run("run-2");   // window 0: safe = the last page

        assertThat(done.outcome()).isEqualTo(BackfillJob.Outcome.DONE);
        assertThat(done.rowsThisRun()).isZero();
        assertThat(done.rowsCopiedTotal()).isEqualTo(total);
        assertTargetEqualsSource();
    }

    @Test
    void aStopRequestEndsAfterTheCurrentPagesCheckpointAndAReRunFinishes() throws Exception {
        BackfillJob[] holder = new BackfillJob[1];
        holder[0] = job("stop", (page, rows) -> {
            if (page == 3) {
                holder[0].requestStop();     // as the SIGTERM hook does, from another thread
            }
        });
        BackfillJob.Report stopped = holder[0].run("run-1");

        assertThat(stopped.outcome()).isEqualTo(BackfillJob.Outcome.STOPPED);
        assertThat(stopped.pagesTotal()).isEqualTo(3);
        assertThat(holder[0].awaitFinished(Duration.ofSeconds(1))).isTrue();
        assertThat(checkpoints.load("stop").orElseThrow().rowsCopied()).isEqualTo(3L * PAGE);

        assertThat(job("stop", (p, rows) -> { }).run("run-2").outcome()).isEqualTo(BackfillJob.Outcome.DONE);
        assertTargetEqualsSource();
    }

    @Test
    void aSecondRunThatTakesOverFencesTheFirst() {
        BackfillJob first = job("fence", (page, rows) -> {
            if (page == 2) {
                checkpoints.claim("fence", "run-B");    // another instance starts and takes the job over
            }
        });

        assertThatThrownBy(() -> first.run("run-A"))
                .isInstanceOf(BackfillRefusedException.class)
                .hasMessageContaining("now owned by run-B");
        Checkpoint cp = checkpoints.load("fence").orElseThrow();
        assertThat(cp.owner()).isEqualTo("run-B");
        assertThat(cp.pages()).isEqualTo(1);           // run-A's page 2 checkpoint was rejected
    }

    @Test
    void transientWriteFailuresAreRetriedAndPersistentOnesStopTheJobBeforeItsCheckpoint() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        EntitlementWriter flaky = row -> calls.incrementAndGet() % 500 == 0      // every 500th write fails once
                ? CompletableFuture.failedFuture(new IllegalStateException("write timeout"))
                : target.upsertAsync(row);
        BackfillJob.Report r = job("flaky", flaky, (p, rows) -> { }).run("run-1");
        assertThat(r.outcome()).isEqualTo(BackfillJob.Outcome.DONE);
        assertThat(r.pageRetries()).isPositive();
        assertTargetEqualsSource();

        EntitlementWriter dead = row -> CompletableFuture.failedFuture(new IllegalStateException("node down"));
        assertThatThrownBy(() -> job("dead", dead, (p, rows) -> { }).run("run-1"))
                .hasMessageContaining("failed 3 times");
        assertThat(checkpoints.load("dead").orElseThrow().pages()).isZero();
    }

    @Test
    void aBackfilledOldCopyNeverOverwritesANewerRowAlreadyInTheTarget() throws Exception {
        String user = firstSourceKey();
        EntitlementRow newer = new EntitlementRow(user, false, "GOLD", 1_000_000, Instant.parse("2026-12-01T00:00:00Z"));
        target.upsert(newer);    // e.g. a dual write that landed before the backfill reached this key

        job("newer", (p, rows) -> { }).run("run-1");

        assertThat(target.find(user)).contains(newer);
    }

    @Test
    void restartCopiesEverythingAgainSafely() throws Exception {
        job("again", (p, rows) -> { }).run("run-1");
        checkpoints.delete("again");

        BackfillJob.Report r = job("again", (p, rows) -> { }).run("run-2");

        assertThat(r.rowsThisRun()).isEqualTo(total);
        assertTargetEqualsSource();
    }

    @Test
    void pagesAreInTheDatabasesKeyOrderAndUseThePrimaryKeyIndex() throws Exception {
        SourcePager pager = new SourcePager(source, 30);
        List<String> keys = new ArrayList<>();
        for (List<EntitlementRow> page = pager.page(SourcePager.START, 1_000); !page.isEmpty();
             page = pager.page(keys.get(keys.size() - 1), 1_000)) {
            page.forEach(r -> keys.add(r.userId()));
        }
        assertThat(keys).hasSize(total).doesNotHaveDuplicates();
        List<String> dbOrder = new ArrayList<>();
        try (Connection c = source.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT user_id FROM entitlements ORDER BY user_id")) {
            while (rs.next()) {
                dbOrder.add(rs.getString(1));
            }
        }
        assertThat(keys).isEqualTo(dbOrder);
        String plan = explain("EXPLAIN SELECT user_id, first_order_eligible, repeat_tier, version, updated_at "
                + "FROM entitlements WHERE user_id > 'usr-0002500' ORDER BY user_id LIMIT 1000");
        assertThat(plan).contains("Index Scan using entitlements_pkey");
    }

    // ---- helpers ----

    /** Source rows the target does not have. */
    static long missingInTarget() throws Exception {
        long missing = 0;
        try (Connection c = source.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT user_id FROM entitlements")) {
            while (rs.next()) {
                if (target.find(rs.getString(1)).isEmpty()) {
                    missing++;
                }
            }
        }
        return missing;
    }

    static void assertTargetEqualsSource() throws Exception {
        long checked = 0;
        try (Connection c = source.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT user_id, first_order_eligible, repeat_tier, version, updated_at FROM entitlements")) {
            while (rs.next()) {
                // updated_at compared at CQL precision (milliseconds, truncated): the documented conversion
                EntitlementRow expected = new EntitlementRow(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getLong(4),
                        ScyllaEntitlementStore.toCqlPrecision(rs.getObject(5, java.time.OffsetDateTime.class).toInstant()));
                assertThat(target.find(expected.userId())).as(expected.userId()).contains(expected);
                checked++;
            }
        }
        assertThat(checked).isEqualTo(total);
        assertThat(session.execute("SELECT count(*) FROM " + KS + ".entitlements").one().getLong(0)).isEqualTo(total);
    }

    static String firstSourceKey() throws Exception {
        return new SourcePager(source, 30).page(SourcePager.START, 1).get(0).userId();
    }

    static String explain(String sql) throws Exception {
        StringBuilder plan = new StringBuilder();
        try (Connection c = source.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                plan.append(rs.getString(1)).append('\n');
            }
        }
        return plan.toString();
    }

    static long count(String sql) throws Exception {
        try (Connection c = source.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static void execute(String sql) throws Exception {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
