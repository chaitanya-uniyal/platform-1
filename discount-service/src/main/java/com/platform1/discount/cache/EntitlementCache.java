package com.platform1.discount.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.entitlement.Entitlement;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** Thin Redis adapter: key naming, serialization, sentinel and jittered TTLs. No loading logic here. */
@Component
public class EntitlementCache {

    private static final Logger log = LoggerFactory.getLogger(EntitlementCache.class);
    /** Versioned key prefix: a format change can ship by bumping "v1" without flushing Redis. */
    private static final String PREFIX = "ent:v1:";
    private static final String ABSENT = "__absent__";

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final EntitlementCacheProperties props;

    public EntitlementCache(StringRedisTemplate redis, ObjectMapper json, EntitlementCacheProperties props) {
        this.redis = redis;
        this.json = json;
        this.props = props;
    }

    public CacheLookup get(String userId) {
        String raw = redis.opsForValue().get(key(userId));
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
            log.warn("Unreadable cache value for key {}, treating as miss", key(userId), e);
            return new CacheLookup.Miss();
        }
    }

    public void put(Entitlement e) {
        try {
            redis.opsForValue().set(key(e.userId()), json.writeValueAsString(e),
                    Ttl.jittered(props.ttl(), props.jitter(), ThreadLocalRandom.current()));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("cannot serialize entitlement", ex);
        }
    }

    /** Negative caching: remember "no row" briefly so unknown users do not hit the database every request. */
    public void putAbsent(String userId) {
        redis.opsForValue().set(key(userId), ABSENT,
                Ttl.jittered(props.negativeTtl(), props.jitter(), ThreadLocalRandom.current()));
    }

    /** Preferred after a write: delete, and let the next read reload the committed row (see Phase 4 notes). */
    public void evict(String userId) {
        redis.delete(key(userId));
    }

    static String key(String userId) {
        return PREFIX + userId;
    }
}
