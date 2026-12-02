package com.platform1.discount.cutover;

import com.platform1.discount.dualwrite.DualWriteEntitlementRepository;
import com.platform1.discount.dualwrite.DualWriteProperties;
import com.platform1.discount.dualwrite.NewStoreUnavailableException;
import com.platform1.discount.dualwrite.ScyllaConnection;
import com.platform1.discount.dualwrite.WriteStrategy;
import com.platform1.discount.dualwrite.WriteStrategySwitch;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.EntitlementSource;
import com.platform1.discount.entitlement.SourceStore;
import com.platform1.discount.migration.scylla.ScyllaEntitlementStore;
import com.platform1.discount.rollout.FeatureFlags;
import com.platform1.discount.rollout.Flag;
import com.platform1.discount.rollout.FlagState;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The read cutover controller: which store answers a user's entitlement reads.
 *
 * <p><b>Routing.</b> A user reads ScyllaDB if {@code bucket(userId, "new-store-reads") < rollout_pct} (feature flag
 * {@code new-store-reads}, the same Murmur3 buckets as every rollout): the same user always takes the same path, and
 * raising the percentage only adds users. Rollback is {@code rollout_pct = 0}, a row update that every instance
 * follows within about 5 s. Flyway V12 refuses the unsafe steps (a raise without a recent parity-scan PASS, reads from
 * a store that is not written).
 *
 * <p><b>Above the cache, not below it.</b> The cache asks {@link #storeFor} before it looks up a key and keeps one
 * namespace per store, so the rollback reaches every read within those 5 s: an answer cached from ScyllaDB is never
 * served to a user who was moved back (it would otherwise live for the cache TTL, 10 min; HANDBOOK Phase 6).
 *
 * <p><b>The write strategy wins over the flag</b>, on every read, as V12 does in the database: nothing reads ScyllaDB
 * under OLD_ONLY (it is not written) and everything reads it under NEW_ONLY (PostgreSQL is not written). An instance
 * may pick up the two switches a few seconds apart; this keeps it safe in between.
 *
 * <p><b>Failures.</b> If ScyllaDB is not connected or a read fails, the read falls back to PostgreSQL while PostgreSQL
 * is still written (every strategy but NEW_ONLY), and the fallback is counted. ScyllaDB reads here are bounded by
 * {@code dual-write.read-timeout} (50 ms), not the write path's 1 s request timeout: a slow ScyllaDB costs a miss at
 * most that much before the fallback (I2 Phase 8 measured both). Under NEW_ONLY there is nothing to fall
 * back to: the error reaches the caller (503). A fallback answer is cached in ScyllaDB's namespace: it is correct (both
 * stores are written), and it expires or is evicted like any other.
 *
 * <p><b>Shadow reads</b> ({@code shadow = true} on the flag, while both stores are written): every miss also reads the
 * other store in the background and compares ({@link StoreShadow}). The served answer never changes.
 *
 * <p><b>Metrics.</b> {@code entitlement.store.read{store}}: latency of each store read that served a miss
 * ({@code postgres} or {@code scylla}; its count is the share actually served by each store).
 * {@code entitlement.store.read.fallbacks{reason}}: ScyllaDB reads that fell back ({@code not_connected},
 * {@code error}). All registered at start, so Prometheus sees each series at 0 first.
 */
@Component
public class ReadCutover implements EntitlementSource {

    private static final Logger log = LoggerFactory.getLogger(ReadCutover.class);

    private final EntitlementRepository old;
    private final ScyllaConnection scylla;
    private final WriteStrategySwitch strategies;
    private final FeatureFlags flags;
    private final StoreShadow shadow;
    private final Duration readTimeout;
    private final Map<SourceStore, Timer> reads;
    private final Counter notConnected;
    private final Counter readErrors;

    public ReadCutover(EntitlementRepository old, ScyllaConnection scylla, WriteStrategySwitch strategies,
                       FeatureFlags flags, StoreShadow shadow, DualWriteProperties props, MeterRegistry metrics) {
        this.old = old;
        this.scylla = scylla;
        this.strategies = strategies;
        this.flags = flags;
        this.shadow = shadow;
        this.readTimeout = props.readTimeout();
        this.reads = Stream.of(SourceStore.values()).collect(Collectors.toUnmodifiableMap(s -> s,
                s -> Timer.builder("entitlement.store.read").tag("store", s.tag()).publishPercentileHistogram()
                        .description("Store reads that served a cache miss").register(metrics)));
        this.notConnected = fallbacks(metrics, "not_connected");
        this.readErrors = fallbacks(metrics, "error");
    }

    private static Counter fallbacks(MeterRegistry metrics, String reason) {
        return Counter.builder("entitlement.store.read.fallbacks").tag("reason", reason)
                .description("ScyllaDB reads served by PostgreSQL instead").register(metrics);
    }

    @Override
    public SourceStore storeFor(String userId) {
        return route(userId, strategies.current(), flags.state(Flag.NEW_STORE_READS));
    }

    /** Which store serves this user now: the strategy first (only a written store is read), then the hash bucket. */
    public static SourceStore route(String userId, WriteStrategy strategy, FlagState flag) {
        if (!strategy.writesNew()) {
            return SourceStore.POSTGRES;
        }
        if (!strategy.writesOld()) {
            return SourceStore.SCYLLA;
        }
        return flag.includes(userId, Flag.NEW_STORE_READS) ? SourceStore.SCYLLA : SourceStore.POSTGRES;
    }

    @Override
    public Optional<Entitlement> load(String userId, SourceStore store) {
        WriteStrategy strategy = strategies.current();
        SourceStore servedBy = store;
        Optional<Entitlement> served;
        if (store == SourceStore.POSTGRES) {
            served = readOld(userId);
        } else {
            try {
                served = readNew(userId);
            } catch (RuntimeException e) {
                if (!strategy.writesOld()) {
                    throw e instanceof NewStoreUnavailableException n ? n
                            : new NewStoreUnavailableException("ScyllaDB read failed under " + strategy + ": " + e.getMessage(), e);
                }
                (e instanceof NewStoreUnavailableException ? notConnected : readErrors).increment();
                log.debug("ScyllaDB read failed for user {}, served from PostgreSQL", userId, e);
                servedBy = SourceStore.POSTGRES;
                served = readOld(userId);
            }
        }
        // Only while both stores are written: otherwise one side is empty by design and every comparison would differ.
        if (flags.state(Flag.NEW_STORE_READS).shadow() && strategy.writesOld() && strategy.writesNew()) {
            shadow.submit(userId, servedBy, served, this::readUntimed);
        }
        return served;
    }

    /** For the shadow: not counted as served. */
    private Optional<Entitlement> readUntimed(SourceStore store, String userId) {
        return store == SourceStore.POSTGRES ? old.find(userId)
                : scylla.requireStore().find(userId, readTimeout).map(DualWriteEntitlementRepository::toEntitlement);
    }

    private Optional<Entitlement> readOld(String userId) {
        return reads.get(SourceStore.POSTGRES).record(() -> old.find(userId));
    }

    private Optional<Entitlement> readNew(String userId) {
        ScyllaEntitlementStore store = scylla.requireStore();
        return reads.get(SourceStore.SCYLLA).record(() -> store.find(userId, readTimeout).map(DualWriteEntitlementRepository::toEntitlement));
    }
}
