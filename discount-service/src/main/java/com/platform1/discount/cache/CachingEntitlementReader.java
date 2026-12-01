package com.platform1.discount.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementReader;
import com.platform1.discount.entitlement.EntitlementSource;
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
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Cache-aside read path: Redis, then the store on a miss ({@link EntitlementSource}: PostgreSQL, or ScyllaDB for the
 * users the read cutover has moved), then write back.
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
    private final LoadingCache<String, Optional<Entitlement>> singleFlight;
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

    public CachingEntitlementReader(EntitlementSource source, EntitlementCache cache, MeterRegistry metrics) {
        this.source = source;
        this.cache = cache;
        this.singleFlight = Caffeine.newBuilder().expireAfterWrite(Duration.ZERO).build(this::load);
        this.lookups = metrics.counter("entitlement.lookups");
        this.dbLoad = Timer.builder("entitlement.db.load").publishPercentileHistogram().register(metrics);
        this.results = Stream.of("hit", "negative_hit", "miss", "error", "write_error", "evict_error")
                .collect(Collectors.toUnmodifiableMap(r -> r, r -> metrics.counter("entitlement.cache", "result", r)));
    }

    @Override
    public Optional<Entitlement> find(String userId) {
        lookups.increment();
        return singleFlight.get(userId);
    }

    /** A cache hit if there is one, otherwise the store; never writes the cache and is not counted as a lookup. */
    @Override
    public Optional<Entitlement> peek(String userId) {
        try {
            CacheLookup lookup = cache.get(userId);
            if (lookup instanceof CacheLookup.Hit hit) {
                return Optional.of(hit.entitlement());
            }
            if (lookup instanceof CacheLookup.NegativeHit) {
                return Optional.empty();
            }
        } catch (RuntimeException e) {
            log.debug("Cache read failed in peek for user {}, using the database", userId, e);
        }
        return source.load(userId);
    }

    /** Called after a write (Phase 4). Delete rather than overwrite: an older writer can never clobber a newer value. */
    public void invalidate(String userId) {
        try {
            cache.evict(userId);
        } catch (RuntimeException e) {
            // The entry will expire via TTL; staleness is bounded by it. Count it so it is visible.
            count("evict_error");
            log.warn("Cache eviction failed for user {}", userId, e);
        }
    }

    private Optional<Entitlement> load(String userId) {
        boolean cacheUsable = true;
        try {
            CacheLookup lookup = cache.get(userId);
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

        Optional<Entitlement> fromDb = dbLoad.record(() -> source.load(userId));
        if (cacheUsable) {
            try {
                fromDb.ifPresentOrElse(cache::put, () -> cache.putAbsent(userId));
            } catch (RuntimeException e) {
                count("write_error");
                log.warn("Cache write failed for user {}", userId, e);
            }
        }
        return fromDb;
    }

    private void count(String result) {
        results.get(result).increment();
    }
}
