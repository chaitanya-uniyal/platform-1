package com.platform1.discount.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.SourceStore;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Thin Redis adapter: key naming, serialization, sentinel and jittered TTLs. No loading logic here.
 *
 * <p>One namespace per {@link SourceStore} (Initiative 2, Phase 6): PostgreSQL answers keep the original keys
 * ({@code ent:v1:<user>}, so the deploy needed no flush), ScyllaDB answers live under {@code ent:scylla:v1:<user>}. A
 * user moved back to PostgreSQL by a rollback reads the PostgreSQL key at once, whatever ScyllaDB put in the cache.
 */
@Component
public class EntitlementCache {

    private static final Logger log = LoggerFactory.getLogger(EntitlementCache.class);
    /** Versioned key prefix: a format change can ship by bumping "v1" without flushing Redis. */
    private static final String PREFIX = "ent:v1:";
    /** Does not start with PREFIX, so no user ID can make the two namespaces collide. */
    private static final String SCYLLA_PREFIX = "ent:scylla:v1:";
    private static final String ABSENT = "__absent__";

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final EntitlementCacheProperties props;

    public EntitlementCache(StringRedisTemplate redis, ObjectMapper json, EntitlementCacheProperties props) {
        this.redis = redis;
        this.json = json;
        this.props = props;
    }

    public CacheLookup get(SourceStore store, String userId) {
        String raw = redis.opsForValue().get(key(store, userId));
        if (raw == null) {
            return new CacheLookup.Miss();
        }
        if (ABSENT.equals(raw)) {
            return new CacheLookup.NegativeHit();
        }
        try {
            return new CacheLookup.Hit(json.readValue(raw, Entitlement.class));
        } catch (JsonProcessingException e) {
            // Corrupt or old-format value: treat as a miss; the caller's reload overwrites it.
            log.warn("Unreadable cache value for key {}, treating as miss", key(store, userId), e);
            return new CacheLookup.Miss();
        }
    }

    public void put(SourceStore store, Entitlement e) {
        try {
            redis.opsForValue().set(key(store, e.userId()), json.writeValueAsString(e),
                    Ttl.jittered(props.ttl(), props.jitter(), ThreadLocalRandom.current()));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("cannot serialize entitlement", ex);
        }
    }

    /** Negative caching: remember "no row" briefly so unknown users do not hit the database every request. */
    public void putAbsent(SourceStore store, String userId) {
        redis.opsForValue().set(key(store, userId), ABSENT,
                Ttl.jittered(props.negativeTtl(), props.jitter(), ThreadLocalRandom.current()));
    }

    /**
     * Preferred after a write: delete, and let the next read reload the committed row (see Phase 4 notes). Both
     * namespaces, in one DEL: a write changes the user's entitlement whichever store their reads use.
     */
    public void evict(String userId) {
        redis.delete(List.of(key(SourceStore.POSTGRES, userId), key(SourceStore.SCYLLA, userId)));
    }

    static String key(SourceStore store, String userId) {
        return (store == SourceStore.SCYLLA ? SCYLLA_PREFIX : PREFIX) + userId;
    }
}
