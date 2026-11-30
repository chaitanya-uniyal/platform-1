package com.platform1.discount.migration.scylla;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ScyllaEntitlementStoreIT {

    static final String KS = "store_it";
    static final Instant T = Instant.parse("2026-11-30T00:00:00Z");

    static CqlSession session;
    static ScyllaEntitlementStore store;

    @BeforeAll
    static void start() {
        session = TestScylla.session(TestScylla.shared());
        new CqlMigrator(session, KS, 1, TestScylla.DATACENTER)
                .migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, KS));
        store = new ScyllaEntitlementStore(session, KS);
    }

    @AfterAll
    static void stop() {
        session.close();
    }

    /** Content is a function of the version, so "the row of version v" is well defined (rule 2). */
    static EntitlementRow row(String user, long version) {
        String tier = version == 1 ? "NONE" : version < 4 ? "BRONZE" : version < 11 ? "SILVER" : "GOLD";
        return new EntitlementRow(user, version == 1, tier, version, T.plusSeconds(version));
    }

    @Test
    void readsBackWhatWasWrittenAndAnUnknownUserIsEmpty() {
        store.upsert(row("u-roundtrip", 7));

        assertThat(store.find("u-roundtrip")).contains(row("u-roundtrip", 7));
        assertThat(store.find("u-nobody")).isEmpty();
        assertThat(store.findAsync("u-roundtrip").toCompletableFuture().join()).contains(row("u-roundtrip", 7));
        assertThat(store.findAsync("u-nobody").toCompletableFuture().join()).isEmpty();
    }

    @Test
    void theHighestVersionWinsInEitherArrivalOrder() {
        store.upsert(row("u-in-order", 3));
        store.upsert(row("u-in-order", 5));
        store.upsert(row("u-reordered", 5));
        store.upsert(row("u-reordered", 3));   // late and stale: must not win

        assertThat(store.find("u-in-order")).contains(row("u-in-order", 5));
        assertThat(store.find("u-reordered")).contains(row("u-reordered", 5));
    }

    @Test
    void replayingAVersionChangesNothing() {
        store.upsert(row("u-replay", 9));
        store.upsert(row("u-replay", 9));
        store.upsert(row("u-replay", 9));

        assertThat(store.find("u-replay")).contains(row("u-replay", 9));
        assertThat(session.execute("SELECT writetime(repeat_tier) AS wt FROM " + KS + ".entitlements WHERE user_id = 'u-replay'")
                .one().getLong("wt")).isEqualTo(9L);
    }

    @Test
    void concurrentWritersInRandomOrderEndAtTheHighestVersion() throws Exception {
        List<Long> versions = new ArrayList<>();
        for (long v = 1; v <= 2_000; v++) {
            versions.add(v);
        }
        Collections.shuffle(versions, new Random(42));
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<?>> writes = new ArrayList<>();
            for (long v : versions) {
                writes.add(pool.submit(() -> store.upsert(row("u-race", v))));
            }
            for (Future<?> w : writes) {
                w.get();
            }
        } finally {
            pool.shutdown();
        }
        assertThat(store.find("u-race")).contains(row("u-race", 2_000));
    }

    @Test
    void hazardOne_aWriteWithoutUsingTimestampBeatsEveryLaterVersion() {
        // Someone writes with the server clock (no USING TIMESTAMP): microseconds since 1970, about 1.7e15.
        session.execute("INSERT INTO " + KS + ".entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at) "
                + "VALUES ('u-poisoned', true, 'NONE', 1, '2026-11-30T00:00:00Z')");
        store.upsert(row("u-poisoned", 50));    // a real, newer version...

        // ...is silently lost: this is why every writer must follow rule 1.
        assertThat(store.find("u-poisoned")).map(EntitlementRow::version).contains(1L);
    }

    @Test
    void hazardTwo_twoDifferentRowsWithTheSameVersionMergeCellByCell() {
        Instant t = T;
        store.upsert(new EntitlementRow("u-merged", true, "BRONZE", 7, t));
        store.upsert(new EntitlementRow("u-merged", false, "SILVER", 7, t));

        // Equal timestamps: each cell keeps the larger value (true > false, "SILVER" > "BRONZE"), so the stored row
        // is (true, SILVER): neither writer wrote it. This is why one version must mean one content (rule 2).
        assertThat(store.find("u-merged")).contains(new EntitlementRow("u-merged", true, "SILVER", 7, t));
    }

    @Test
    void rowsAreValidated() {
        assertThatThrownBy(() -> new EntitlementRow("u", false, "GOLD", 0, T)).hasMessageContaining("version");
        assertThatThrownBy(() -> new EntitlementRow(" ", false, "GOLD", 1, T)).hasMessageContaining("userId");
        assertThatThrownBy(() -> new EntitlementRow("u", false, "PLATINUM", 1, T)).hasMessageContaining("repeatTier");
        assertThatThrownBy(() -> new EntitlementRow("u", false, "GOLD", 1, null)).hasMessageContaining("updatedAt");
    }
}
