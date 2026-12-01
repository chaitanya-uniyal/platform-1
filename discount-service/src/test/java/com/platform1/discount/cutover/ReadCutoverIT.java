package com.platform1.discount.cutover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.cache.CachingEntitlementReader;
import com.platform1.discount.dualwrite.DualWriteEntitlementRepository;
import com.platform1.discount.dualwrite.EntitlementOutbox;
import com.platform1.discount.dualwrite.OutboxRelay;
import com.platform1.discount.dualwrite.ScyllaConnection;
import com.platform1.discount.dualwrite.WriteStrategy;
import com.platform1.discount.dualwrite.WriteStrategySwitch;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.entitlement.SourceStore;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.CqlMigrator;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.rollout.FeatureFlags;
import com.platform1.discount.rollout.Flag;
import com.platform1.discount.rollout.FlagState;
import com.platform1.discount.support.MigrationSteps;
import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.scylladb.ScyllaDBContainer;

/**
 * The read cutover against real PostgreSQL, Redis and ScyllaDB, through the cache, as a request reads. The two stores
 * are given DIFFERENT data on purpose (same version, other tier: what corruption looks like), so every answer shows
 * which store it came from. Rechecks run at once (shadow-recheck-delay 0).
 */
@SpringBootTest(properties = {"dual-write.keyspace=cutover_it", "dual-write.relay-interval=1h",
        "dual-write.relay-min-age=0s", "dual-write.connect-retry-interval=1s", "rollout.shadow-recheck-delay=0s"})
@Import(TestcontainersConfig.class)
class ReadCutoverIT {

    static final String KS = "cutover_it";
    static final Instant T = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    static final ScyllaDBContainer scylla = TestScylla.shared();
    static CqlSession cql;
    static ScyllaEntitlementStore newStore;

    @DynamicPropertySource
    static void scylla(DynamicPropertyRegistry registry) {
        registry.add("dual-write.contact-points",
                () -> scylla.getContactPoint().getHostString() + ":" + scylla.getContactPoint().getPort());
    }

    @BeforeAll
    static void schema() {
        cql = TestScylla.session(scylla);
        new CqlMigrator(cql, KS, 1, TestScylla.DATACENTER).migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, KS));
        newStore = new ScyllaEntitlementStore(cql, KS);
    }

    @Autowired CachingEntitlementReader reader;
    @Autowired EntitlementRepository oldStore;
    @Autowired EntitlementOutbox outbox;
    @Autowired OutboxRelay relay;
    @Autowired ScyllaConnection connection;
    @Autowired WriteStrategySwitch strategy;
    @Autowired FeatureFlags flags;
    @Autowired MeterRegistry metrics;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    MigrationSteps steps;

    @BeforeEach
    void connect() {
        steps = new MigrationSteps(jdbc);
        await().atMost(Duration.ofSeconds(30)).until(() -> connection.store().isPresent());
    }

    @AfterEach
    void reset() {
        steps.reset();
        refresh();
        jdbc.sql("DELETE FROM entitlement_outbox").update();
    }

    /** What an instance does within dual-write.strategy-refresh-after and rollout.flag-refresh-after. */
    void refresh() {
        strategy.invalidate();
        flags.invalidate();
    }

    void cutover(int pct, boolean shadow) {
        steps.moveTo(WriteStrategy.DUAL_OLD_PRIMARY, pct, shadow);
        refresh();
    }

    /** PostgreSQL says NONE and ScyllaDB says GOLD for the same version: the answer names its store. */
    String userWithDifferentStores() {
        String u = "rc-" + UUID.randomUUID();
        oldStore.upsertIfNewer(new Entitlement(u, true, RepeatTier.NONE, 1, T));
        newStore.upsert(new EntitlementRow(u, true, "GOLD", 1, T));
        return u;
    }

    RepeatTier served(String u) {
        return reader.find(u).orElseThrow().repeatTier();
    }

    double count(String name, String... tags) {
        return metrics.counter(name, tags).count();
    }

    @Test
    void eachUserIsServedByTheStoreItsHashPicksAndTheShadowCountsTheOtherSide() {
        cutover(30, true);
        List<String> users = IntStream.range(0, 200).mapToObj(i -> userWithDifferentStores()).toList();
        double scyllaBefore = metrics.timer("entitlement.store.read", "store", "scylla").count();
        double confirmedBefore = count("entitlement.read.shadow.mismatch", "difference", "SAME_VERSION_DIFFERENT",
                "outcome", "confirmed");

        long fromScylla = users.stream().filter(u -> {
            boolean routed = ReadCutover.route(u, WriteStrategy.DUAL_OLD_PRIMARY, new FlagState(30, true))
                    == SourceStore.SCYLLA;
            assertThat(served(u)).as(u).isEqualTo(routed ? RepeatTier.GOLD : RepeatTier.NONE);
            assertThat(served(u)).as("sticky: " + u).isEqualTo(routed ? RepeatTier.GOLD : RepeatTier.NONE);
            return routed;
        }).count();

        assertThat(fromScylla).isBetween(35L, 85L);   // about 30% of 200 (sd 6.5: random user IDs)
        assertThat(metrics.timer("entitlement.store.read", "store", "scylla").count() - scyllaBefore).isEqualTo(fromScylla);
        // Every miss was compared with the other store and the injected difference confirmed (second reads were hits).
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(count("entitlement.read.shadow.mismatch",
                "difference", "SAME_VERSION_DIFFERENT", "outcome", "confirmed") - confirmedBefore).isEqualTo(200));
    }

    /**
     * The plan's rollback is rollout_pct = 0. With a cache in front of the stores, entries loaded from ScyllaDB would
     * outlive it (cache TTL 10 min): the very data the rollback is meant to stop would keep being served.
     */
    @Test
    void theRollbackTakesEffectForUsersWhoseScyllaAnswerIsCached() {
        cutover(100, false);
        String u = userWithDifferentStores();
        assertThat(served(u)).isEqualTo(RepeatTier.GOLD);    // from ScyllaDB, and now in Redis

        cutover(0, false);                                   // the rollback

        assertThat(served(u)).isEqualTo(RepeatTier.NONE);
    }

    /**
     * DUAL_OLD_PRIMARY: PostgreSQL and the outbox commit together, the consumer evicts the key, and ScyllaDB gets the
     * write afterwards (the after-commit delivery or the relay). A miss in that gap, for a user who reads ScyllaDB,
     * caches the old row; nothing evicts it again when ScyllaDB catches up.
     */
    @Test
    void aDeliveryToScyllaAfterTheCacheWasFilledFromItIsNotHiddenByTheCache() {
        cutover(100, false);
        String u = "rc-" + UUID.randomUUID();
        Entitlement v1 = new Entitlement(u, true, RepeatTier.NONE, 1, T);
        Entitlement v2 = new Entitlement(u, false, RepeatTier.BRONZE, 2, T.plusSeconds(1));
        oldStore.upsertIfNewer(v1);
        newStore.upsert(DualWriteEntitlementRepository.toRow(v1));

        // The dual write of v2, up to the point where only ScyllaDB is behind (its delivery is the relay's job here).
        tx.executeWithoutResult(s -> {
            oldStore.upsertIfNewer(v2);
            outbox.enqueue(DualWriteEntitlementRepository.toRow(v2));
        });
        reader.invalidate(u);                                // what the consumer does after the commit
        assertThat(reader.find(u)).hasValueSatisfying(e -> assertThat(e.version()).isEqualTo(1));   // the gap

        assertThat(relay.relayOnce()).isEqualTo(1);          // ScyllaDB has v2 now

        assertThat(reader.find(u)).hasValueSatisfying(e -> assertThat(e.version()).isEqualTo(2));
    }

    @Test
    void underNewOnlyScyllaServesEveryoneWhateverTheFlagSays() {
        steps.moveTo(WriteStrategy.NEW_ONLY, 100, false);
        refresh();
        String u = userWithDifferentStores();
        assertThat(flags.state(Flag.NEW_STORE_READS).rolloutPct()).isEqualTo(100);
        assertThat(served(u)).isEqualTo(RepeatTier.GOLD);
        steps.setStrategy(WriteStrategy.DUAL_NEW_PRIMARY);  // so reset() can walk back
    }
}
