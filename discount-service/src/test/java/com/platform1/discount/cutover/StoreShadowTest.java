package com.platform1.discount.cutover;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.dualwrite.NewStoreUnavailableException;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.entitlement.SourceStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;

class StoreShadowTest {

    static final Instant T = Instant.parse("2026-12-01T10:00:00.123456Z");   // microseconds: PostgreSQL precision

    final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    final List<Runnable> rechecks = new ArrayList<>();
    final StoreShadow shadow = new StoreShadow(Runnable::run, rechecks::add, metrics);
    /** What each store holds now; the test changes it between the first look and the recheck. */
    final Map<SourceStore, Optional<Entitlement>> stores = new EnumMap<>(SourceStore.class);

    /** As PostgreSQL holds it (microseconds). */
    static Optional<Entitlement> e(long version, RepeatTier tier) {
        return Optional.of(new Entitlement("u1", false, tier, version, T));
    }

    /** As ScyllaDB holds it: CQL timestamps are milliseconds. */
    static Optional<Entitlement> n(long version, RepeatTier tier) {
        return Optional.of(new Entitlement("u1", false, tier, version, T.truncatedTo(ChronoUnit.MILLIS)));
    }

    void submit(SourceStore servedBy) {
        shadow.submit("u1", servedBy, stores.get(servedBy), (s, u) -> stores.get(s));
    }

    void runRechecks() {
        rechecks.forEach(Runnable::run);
        rechecks.clear();
    }

    double mismatch(String difference, String outcome) {
        return metrics.counter("entitlement.read.shadow.mismatch", "difference", difference, "outcome", outcome).count();
    }

    double comparisons() {
        return metrics.counter("entitlement.read.shadow.comparisons").count();
    }

    @Test
    void equalStoresCountNothingButTheComparison() {
        stores.put(SourceStore.POSTGRES, e(4, RepeatTier.SILVER));
        stores.put(SourceStore.SCYLLA, n(4, RepeatTier.SILVER));   // equal once PostgreSQL's microseconds are cut to CQL's milliseconds

        submit(SourceStore.POSTGRES);

        assertThat(comparisons()).isEqualTo(1);
        assertThat(rechecks).isEmpty();
    }

    @Test
    void aDualWriteStillInFlightIsTransient() {
        stores.put(SourceStore.POSTGRES, e(5, RepeatTier.GOLD));
        stores.put(SourceStore.SCYLLA, n(4, RepeatTier.SILVER));   // the outbox has not delivered v5 yet
        submit(SourceStore.POSTGRES);
        assertThat(rechecks).hasSize(1);

        stores.put(SourceStore.SCYLLA, n(5, RepeatTier.GOLD));     // delivered before the recheck
        runRechecks();

        assertThat(mismatch("STALE_IN_NEW", "transient")).isEqualTo(1);
        assertThat(mismatch("STALE_IN_NEW", "confirmed")).isZero();
    }

    @Test
    void aDifferenceThatStaysIsConfirmedUnderTheClassFoundAtTheRecheck() {
        stores.put(SourceStore.POSTGRES, e(4, RepeatTier.SILVER));
        stores.put(SourceStore.SCYLLA, n(4, RepeatTier.GOLD));     // same version, other content: corruption or a rogue writer
        submit(SourceStore.SCYLLA);                                 // served from ScyllaDB: PostgreSQL is still the "old" side
        runRechecks();
        assertThat(mismatch("SAME_VERSION_DIFFERENT", "confirmed")).isEqualTo(1);

        stores.put(SourceStore.POSTGRES, Optional.empty());         // only in ScyllaDB
        submit(SourceStore.SCYLLA);
        runRechecks();
        assertThat(mismatch("MISSING_IN_OLD", "confirmed")).isEqualTo(1);

        stores.put(SourceStore.POSTGRES, e(6, RepeatTier.GOLD));
        stores.put(SourceStore.SCYLLA, Optional.empty());
        submit(SourceStore.POSTGRES);
        stores.put(SourceStore.SCYLLA, n(5, RepeatTier.GOLD));      // something arrived, but not the latest
        runRechecks();
        assertThat(mismatch("STALE_IN_NEW", "confirmed")).isEqualTo(1);
        assertThat(mismatch("MISSING_IN_NEW", "confirmed")).isZero();
    }

    double skipped(String reason) {
        return metrics.counter("entitlement.read.shadow.skipped", "reason", reason).count();
    }

    @Test
    void aFailingReadOrAFullQueueNeverReachesTheRequest() {
        stores.put(SourceStore.POSTGRES, e(4, RepeatTier.SILVER));
        shadow.submit("u1", SourceStore.POSTGRES, stores.get(SourceStore.POSTGRES), (s, u) -> {
            throw new IllegalStateException("read timed out");
        });
        assertThat(metrics.counter("entitlement.read.shadow.errors").count()).isEqualTo(1);

        StoreShadow full = new StoreShadow(r -> {
            throw new RejectedExecutionException("queue full");
        }, rechecks::add, metrics);
        full.submit("u1", SourceStore.POSTGRES, stores.get(SourceStore.POSTGRES), (s, u) -> stores.get(s));
        assertThat(skipped("queue_full")).isEqualTo(1);
    }

    /** I2 Phase 6 open issue: the first second after a switch (no ScyllaDB session yet) showed up as shadow errors. */
    @Test
    void aStoreThatIsNotConnectedYetIsASkipNotAnError() {
        stores.put(SourceStore.POSTGRES, e(4, RepeatTier.SILVER));
        stores.put(SourceStore.SCYLLA, n(3, RepeatTier.BRONZE));
        boolean[] connected = {false};
        StoreShadow.StoreReader reader = (s, u) -> {
            if (s == SourceStore.SCYLLA && !connected[0]) {
                throw new NewStoreUnavailableException("ScyllaDB is not connected (yet)");
            }
            return stores.get(s);
        };

        shadow.submit("u1", SourceStore.POSTGRES, stores.get(SourceStore.POSTGRES), reader);   // first look: no session
        assertThat(skipped("not_connected")).isEqualTo(1);
        assertThat(comparisons()).isZero();
        assertThat(rechecks).isEmpty();

        connected[0] = true;
        shadow.submit("u1", SourceStore.POSTGRES, stores.get(SourceStore.POSTGRES), reader);   // a difference ...
        connected[0] = false;
        runRechecks();                                                                          // ... rechecked without a session

        assertThat(skipped("not_connected")).isEqualTo(2);
        assertThat(comparisons()).isEqualTo(1);
        assertThat(metrics.counter("entitlement.read.shadow.errors").count()).isZero();
        assertThat(mismatch("STALE_IN_NEW", "confirmed")).isZero();
    }
}
