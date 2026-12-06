package com.platform1.discount.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementReader;
import com.platform1.discount.entitlement.EntitlementSource;
import com.platform1.discount.entitlement.SourceStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Cache-aside read path: Redis, then the store on a miss ({@link EntitlementSource}: PostgreSQL, or ScyllaDB for the
 * users the read cutover has moved), then write back. The store is decided first and the cache entry is keyed by it
 * ({@link EntitlementCache} namespaces), so a cutover step or a rollback never serves an answer cached from the other
 * store.
 *
 * <p><b>Single-flight.</b> When a hot key expires, hundreds of concurrent requests miss it at once and
 * would all query the database (a cache stampede). The Caffeine LoadingCache runs the loader for a key
 * at most once at a time; concurrent callers for the same key wait for that one result. Its own TTL is
 * zero: we want request coalescing, not a second cache layer with its own staleness.
 *
 * <p><b>Scope and limits.</b> This is per JVM. With N instances, up to N loads can still hit the
 * database for one key. A cross-instance version needs a distributed lock or lease in Redis
 * ({@code SET lock:key token NX PX 2000}, losers briefly wait/poll or serve stale), or probabilistic early
 * refresh (XFetch) so keys are refreshed before they expire. Both add failure modes (lock expiry, Redis
 * round trips), so we take the simple in-process version and document this gap.
 *
 * <p><b>Redis is an optimisation, not a dependency.</b> Any Redis error degrades to a database read.
 */
@Primary
@Component
public class CachingEntitlementReader implements EntitlementReader {

    private static final Logger log = LoggerFactory.getLogger(CachingEntitlementReader.class);

    private final EntitlementSource source;
    private final EntitlementCache cache;
    private final CacheTiers tiers;
    private final LoadingCache<Key, Optional<Entitlement>> singleFlight;
    /** Every call to find(), so lookups minus entitlement.cache loads = callers that shared another's load. */
    private final Counter lookups;
    /** The PostgreSQL read on a cache miss or a cache error. */
    private final Timer dbLoad;
    /**
     * entitlement.cache{result}, registered at startup: a series created at its first increment is invisible to
     * Prometheus increase() for that increment (Phase 8 lost a burst of 52 errors that way, as Phase 7 did mismatches).
     * One of hit / negative_hit / miss / error (a failed READ) per load, so their sum is the number of loads;
     * write_error (the write-back after a miss) and evict_error (invalidate) are extra events, not loads. Until the
     * Phase 8 review both were counted as "error", so a miss whose write-back failed counted as two loads.
     */
    private final Map<String, Counter> results;

    /** entitlement.cache.tier.lookups{tier}: which tier answered each lookup (Phase 7). */
    private final Map<CacheTier, Counter> tierLookups;
    /** entitlement.cache.tier.errors{tier,op}: a failed write to a tier other than the one that served the read. */
    private final Map<String, Counter> tierErrors;

    public CachingEntitlementReader(EntitlementSource source, EntitlementCache cache, CacheTiers tiers, MeterRegistry metrics) {
        this.source = source;
        this.cache = cache;
        this.tiers = tiers;
        this.tierLookups = Stream.of(CacheTier.values()).collect(Collectors.toUnmodifiableMap(t -> t,
                t -> metrics.counter("entitlement.cache.tier.lookups", "tier", t.tag())));
        this.tierErrors = Stream.of(CacheTier.values()).flatMap(t -> Stream.of("put", "evict").map(op -> t.tag() + "/" + op))
                .collect(Collectors.toUnmodifiableMap(k -> k, k -> metrics.counter("entitlement.cache.tier.errors",
                        "tier", k.substring(0, k.indexOf('/')), "op", k.substring(k.indexOf('/') + 1))));
        this.singleFlight = Caffeine.newBuilder().expireAfterWrite(Duration.ZERO).build(this::load);
        this.lookups = metrics.counter("entitlement.lookups");
        this.dbLoad = Timer.builder("entitlement.db.load").publishPercentileHistogram().register(metrics);
        this.results = Stream.of("hit", "negative_hit", "miss", "error", "write_error", "evict_error")
                .collect(Collectors.toUnmodifiableMap(r -> r, r -> metrics.counter("entitlement.cache", "result", r)));
    }

    /** One cache entry: a user in one store's namespace, on one tier. */
    private record Key(CacheTier tier, SourceStore store, String userId) {
    }

    @Override
    public Optional<Entitlement> find(String userId) {
        lookups.increment();
        CacheTier tier = tiers.readTier(userId);
        tierLookups.get(tier).increment();
        return singleFlight.get(new Key(tier, source.storeFor(userId), userId));
    }

    /** A cache hit if there is one, otherwise the store; never writes the cache and is not counted as a lookup. */
    @Override
    public Optional<Entitlement> peek(String userId) {
        SourceStore store = source.storeFor(userId);
        try {
            CacheLookup lookup = cache.get(tiers.readTier(userId), store, userId);
            if (lookup instanceof CacheLookup.Hit hit) {
                return Optional.of(hit.entitlement());
            }
            if (lookup instanceof CacheLookup.NegativeHit) {
                return Optional.empty();
            }
        } catch (RuntimeException e) {
            log.debug("Cache read failed in peek for user {}, using the database", userId, e);
        }
        return source.load(userId, store);
    }

    /**
     * Called after a write (Phase 4). Delete rather than overwrite: an older writer can never clobber a newer value.
     * Every written tier (Phase 7): a tier that is not evicted would keep the old entitlement until its TTL.
     */
    public void invalidate(String userId) {
        forEachWrittenTier(userId, tier -> cache.evict(tier, userId));
    }

    /**
     * After a write of {@code version} commits (sweep after I3a, row 30): a fence instead of a delete, so a read that
     * loaded the older row before the commit cannot put it back afterwards (the plain delete left that window open
     * for up to a TTL). The writers call this one.
     */
    public void invalidate(String userId, long version) {
        forEachWrittenTier(userId, tier -> cache.fence(tier, userId, version));
    }

    private void forEachWrittenTier(String userId, Consumer<CacheTier> action) {
        for (CacheTier tier : tiers.writes().tiers()) {
            try {
                action.accept(tier);
            } catch (RuntimeException e) {
                // The entry will expire via TTL; staleness is bounded by it. Count it so it is visible.
                count("evict_error");
                tierErrors.get(tier.tag() + "/evict").increment();
                log.warn("Cache eviction failed for user {} on {}", userId, tier, e);
            }
        }
    }

    private Optional<Entitlement> load(Key key) {
        String userId = key.userId();
        boolean cacheUsable = true;
        try {
            CacheLookup lookup = cache.get(key.tier(), key.store(), userId);
            switch (lookup) {
                case CacheLookup.Hit hit -> {
                    count("hit");
                    return Optional.of(hit.entitlement());
                }
                case CacheLookup.NegativeHit ignored -> {
                    count("negative_hit");
                    return Optional.empty();
                }
                case CacheLookup.Miss ignored -> count("miss");
            }
        } catch (RuntimeException e) {
            cacheUsable = false;
            count("error");
            log.warn("Cache read failed for user {}, falling back to database", userId, e);
        }

        Optional<Entitlement> fromDb = dbLoad.record(() -> source.load(userId, key.store()));
        if (cacheUsable) {
            try {
                fill(key.tier(), key, fromDb);
            } catch (RuntimeException e) {
                count("write_error");
                log.warn("Cache write failed for user {}", userId, e);
            }
            // The other written tier gets the same entry (Phase 7), so it stays a warm fallback. Synchronous on purpose:
            // a delayed fill could land after a later eviction and leave an old entitlement there. A failure is
            // counted, never passed to the request.
            for (CacheTier other : tiers.writes().tiers()) {
                if (other != key.tier()) {
                    try {
                        fill(other, key, fromDb);
                    } catch (RuntimeException e) {
                        tierErrors.get(other.tag() + "/put").increment();
                        log.debug("Cache write to {} failed for user {}", other, userId, e);
                    }
                }
            }
        }
        return fromDb;
    }

    private void fill(CacheTier tier, Key key, Optional<Entitlement> value) {
        value.ifPresentOrElse(e -> cache.put(tier, key.store(), e), () -> cache.putAbsent(tier, key.store(), key.userId()));
    }

    private void count(String result) {
        results.get(result).increment();
    }
}
