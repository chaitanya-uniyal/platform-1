package com.platform1.discount.dualwrite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.consumer.EntitlementEventProcessor;
import com.platform1.discount.consumer.ProcessResult;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.KnownUsers;
import com.platform1.discount.entitlement.OrderStateChange;
import com.platform1.discount.entitlement.OrderStatus;
import com.platform1.discount.migration.TestScylla;
import com.platform1.discount.migration.entitlement.EntitlementRow;
import com.platform1.discount.migration.scylla.CqlMigrator;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.support.MigrationSteps;
import com.platform1.discount.support.TestcontainersConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.scylladb.ScyllaDBContainer;

/**
 * The write path under every strategy, against real PostgreSQL and ScyllaDB. ScyllaDB outages are made with
 * {@code docker pause} (a hung node: requests time out). The relay's own schedule is slowed down so the tests drive it.
 */
@SpringBootTest(properties = {"dual-write.keyspace=dualwrite_it", "dual-write.relay-interval=1h",
        "dual-write.relay-min-age=0s", "dual-write.connect-retry-interval=1s", "dual-write.request-timeout=1s"})
@Import(TestcontainersConfig.class)
class DualWriteIT {

    static final String KS = "dualwrite_it";
    // Started when the class loads: @BeforeAll runs before Spring asks @DynamicPropertySource for the contact point.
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

    @Autowired EntitlementEventProcessor processor;
    @Autowired WriteStrategySwitch strategy;
    @Autowired EntitlementRepository oldStore;
    @Autowired KnownUsers knownUsers;
    @Autowired OutboxRelay relay;
    @Autowired ScyllaConnection connection;
    @Autowired JdbcClient jdbc;

    @AfterEach
    void reset() {
        unpause();
        use(WriteStrategy.OLD_ONLY);
        jdbc.sql("DELETE FROM entitlement_outbox").update();
    }

    /** Through the allowed steps (V12): NEW_ONLY needs every read on ScyllaDB first. */
    void use(WriteStrategy s) {
        new MigrationSteps(jdbc).moveTo(s, s == WriteStrategy.NEW_ONLY ? 100 : 0, false);
        strategy.invalidate();
        assertThat(strategy.current()).isEqualTo(s);
    }

    String newUser() {
        String u = "dw-" + UUID.randomUUID();
        knownUsers.register(u);
        return u;
    }

    ProcessResult event(String user, int countableOrders, long version) {
        return processor.process(new OrderStateChange("e-" + UUID.randomUUID(), user, "o-" + version, OrderStatus.PLACED,
                countableOrders, version, Instant.now()));
    }

    Optional<Long> oldVersion(String user) {
        return oldStore.find(user).map(e -> e.version());
    }

    Optional<Long> newVersion(String user) {
        return newStore.find(user).map(EntitlementRow::version);
    }

    long outboxRows() {
        return jdbc.sql("SELECT count(*) FROM entitlement_outbox").query(Long.class).single();
    }

    void connected() {
        await().atMost(Duration.ofSeconds(30)).until(() -> connection.store().isPresent());
    }

    @Test
    void oldOnlyWritesOnlyPostgres() {
        use(WriteStrategy.OLD_ONLY);
        String u = newUser();

        assertThat(event(u, 1, 1)).isEqualTo(ProcessResult.APPLIED);

        assertThat(oldVersion(u)).contains(1L);
        assertThat(newVersion(u)).isEmpty();
        assertThat(outboxRows()).isZero();
    }

    @Test
    void dualOldPrimaryWritesBothAndTheOutboxRowIsGoneOnceScyllaAcknowledged() {
        use(WriteStrategy.DUAL_OLD_PRIMARY);
        connected();
        String u = newUser();

        assertThat(event(u, 3, 7)).isEqualTo(ProcessResult.APPLIED);

        await().atMost(Duration.ofSeconds(10)).until(() -> newVersion(u).equals(Optional.of(7L)) && outboxRows() == 0);
        EntitlementRow inOld = DualWriteEntitlementRepository.toRow(oldStore.find(u).orElseThrow());
        EntitlementRow expected = new EntitlementRow(inOld.userId(), inOld.firstOrderEligible(), inOld.repeatTier(),
                inOld.version(), ScyllaEntitlementStore.toCqlPrecision(inOld.updatedAt()));
        assertThat(newStore.find(u)).contains(expected);   // same row, updated_at at CQL precision
    }

    @Test
    void dualOldPrimaryWithScyllaDownStillCommitsPostgresAndTheRelayCatchesUpLater() {
        use(WriteStrategy.DUAL_OLD_PRIMARY);
        connected();
        String u = newUser();
        assertThat(connection.nodesUp()).isEqualTo(1);
        pause();

        assertThat(event(u, 1, 4)).isEqualTo(ProcessResult.APPLIED);   // ScyllaDB down does NOT fail the event
        // Sweep after I3a (row 36): the session stays ("connected" 1) but the driver sees the node DOWN.
        await().atMost(Duration.ofSeconds(30)).until(() -> connection.nodesUp() == 0);
        assertThat(connection.store()).isPresent();

        assertThat(oldVersion(u)).contains(4L);
        assertThat(outboxRows()).isEqualTo(1);                         // owed to ScyllaDB, durably
        await().pollDelay(Duration.ofMillis(1500)).atMost(Duration.ofSeconds(10)).until(() -> true);  // after-commit timed out
        relay.relayOnce();                                              // still down: rescheduled with the error
        Integer attempts = jdbc.sql("SELECT attempts FROM entitlement_outbox").query(Integer.class).single();
        assertThat(attempts).isEqualTo(1);
        assertThat(jdbc.sql("SELECT last_error IS NOT NULL FROM entitlement_outbox").query(Boolean.class).single()).isTrue();

        unpause();
        await().atMost(Duration.ofSeconds(60)).until(() -> connection.nodesUp() == 1);
        jdbc.sql("UPDATE entitlement_outbox SET next_attempt_at = now()").update();   // skip the backoff
        await().atMost(Duration.ofSeconds(20)).until(() -> relay.relayOnce() > 0 || outboxRows() == 0);
        assertThat(newVersion(u)).contains(4L);
        assertThat(outboxRows()).isZero();
    }

    @Test
    void aCrashAfterThePostgresCommitBeforeTheScyllaWriteIsRepairedByTheRelay() {
        connected();
        String u = newUser();
        // What a process killed right after the commit leaves behind: the outbox row, no ScyllaDB write.
        jdbc.sql("INSERT INTO entitlement_outbox (user_id, first_order_eligible, repeat_tier, version, updated_at) "
                + "VALUES (:u, false, 'GOLD', 12, now())").param("u", u).update();

        assertThat(relay.relayOnce()).isEqualTo(1);

        assertThat(newVersion(u)).contains(12L);
        assertThat(outboxRows()).isZero();
    }

    @Test
    void dualNewPrimaryWritesScyllaFirstAndAScyllaFailureFailsTheWholeEvent() {
        use(WriteStrategy.DUAL_NEW_PRIMARY);
        connected();
        String u = newUser();
        pause();

        assertThatThrownBy(() -> event(u, 1, 2)).isInstanceOf(RuntimeException.class);
        assertThat(oldVersion(u)).isEmpty();               // rolled back: no PostgreSQL write, no dedupe row
        unpause();
        await().atMost(Duration.ofSeconds(20)).ignoreExceptions().until(() -> event(u, 1, 2) == ProcessResult.APPLIED);

        assertThat(newVersion(u)).contains(2L);
        assertThat(oldVersion(u)).contains(2L);
        assertThat(outboxRows()).isZero();
    }

    /**
     * I2 Phase 8, drill 2: under DUAL_NEW_PRIMARY an event wrote ScyllaDB, then its PostgreSQL write failed (the
     * transaction rolled back, the event went to the retry topic). The retry reads ScyllaDB, the source of truth, which
     * already has this version: the event is stale. It must still bring PostgreSQL up to ScyllaDB's row, or PostgreSQL
     * keeps the old version for good (and a rollback to DUAL_OLD_PRIMARY would serve it).
     */
    @Test
    void underDualNewPrimaryTheRetryOfAHalfSucceededEventCompletesPostgres() {
        use(WriteStrategy.DUAL_NEW_PRIMARY);
        connected();
        String u = newUser();
        assertThat(event(u, 1, 1)).isEqualTo(ProcessResult.APPLIED);
        // Attempt 1 of the next event: ScyllaDB took v2, then PostgreSQL failed.
        newStore.upsert(new EntitlementRow(u, false, "BRONZE", 2, Instant.parse("2026-12-02T12:00:00Z")));
        assertThat(oldVersion(u)).contains(1L);

        assertThat(event(u, 2, 2)).isEqualTo(ProcessResult.STALE);   // the retry: ScyllaDB already has v2

        assertThat(oldVersion(u)).contains(2L);
        assertThat(oldStore.find(u).orElseThrow().repeatTier().name()).isEqualTo("BRONZE");
        assertThat(event(u, 2, 2)).isEqualTo(ProcessResult.STALE);   // a duplicate later changes nothing
        assertThat(oldVersion(u)).contains(2L);
    }

    @Test
    void newOnlyWritesOnlyScyllaAndDecidesStalenessFromScylla() {
        use(WriteStrategy.NEW_ONLY);
        connected();
        String u = newUser();

        assertThat(event(u, 5, 9)).isEqualTo(ProcessResult.APPLIED);
        assertThat(newVersion(u)).contains(9L);
        assertThat(oldVersion(u)).isEmpty();
        assertThat(event(u, 4, 8)).isEqualTo(ProcessResult.STALE);   // ScyllaDB (v9) is the source of truth now
        assertThat(newVersion(u)).contains(9L);
    }

    @Test
    void theStrategyIsSwitchedByARowWithoutARestart() {
        String u = newUser();
        use(WriteStrategy.OLD_ONLY);
        event(u, 1, 1);
        assertThat(newVersion(u)).isEmpty();

        use(WriteStrategy.DUAL_OLD_PRIMARY);
        connected();
        event(u, 2, 2);

        await().atMost(Duration.ofSeconds(10)).until(() -> newVersion(u).equals(Optional.of(2L)));
        assertThat(oldVersion(u)).contains(2L);
    }

    static void pause() {
        DockerClientFactory.instance().client().pauseContainerCmd(scylla.getContainerId()).exec();
    }

    static void unpause() {
        try {
            DockerClientFactory.instance().client().unpauseContainerCmd(scylla.getContainerId()).exec();
        } catch (RuntimeException notPaused) {
            // already running
        }
    }
}
