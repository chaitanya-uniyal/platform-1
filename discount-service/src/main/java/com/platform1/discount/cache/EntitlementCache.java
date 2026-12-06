package com.platform1.discount.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.SourceStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Thin Redis adapter: key naming, serialization, sentinel and jittered TTLs. No loading logic here.
 *
 * <p>One namespace per {@link SourceStore} (Initiative 2, Phase 6): PostgreSQL answers keep the original keys
 * ({@code ent:v1:<user>}, so the deploy needed no flush), ScyllaDB answers live under {@code ent:scylla:v1:<user>}. A
 * user moved back to PostgreSQL by a rollback reads the PostgreSQL key at once, whatever ScyllaDB put in the cache.
 *
 * <p>Every call names its {@link CacheTier} (Redis or Dragonfly, Initiative 2, Phase 7): the same keys and values on
 * either server; which tiers are read and written is decided by {@link CacheTiers}.
 */
@Component
public class EntitlementCache {

    private static final Logger log = LoggerFactory.getLogger(EntitlementCache.class);
    /** Versioned key prefix: a format change can ship by bumping "v1" without flushing Redis. */
    private static final String PREFIX = "ent:v1:";
    /** Does not start with PREFIX, so no user ID can make the two namespaces collide. */
    private static final String SCYLLA_PREFIX = "ent:scylla:v1:";
    private static final String ABSENT = "__absent__";
    /**
     * Written by a writer after its commit instead of a delete (sweep after I3a, row 30): {@code __fence__:<version>}.
     * A reader sees a miss; a fill older than the fence is refused. Without it, a reader that loaded the row BEFORE the
     * write could put the older value back after the write's delete, and it would stay until the TTL.
     */
    static final String FENCE = "__fence__:";
    /**
     * One atomic fill (Lua: Redis and Dragonfly run a script without interleaving other commands). KEYS[1] the key;
     * ARGV[1] the value, ARGV[2] its version ('' for "absent"), ARGV[3] the TTL in ms. Refused (0) when the key holds a
     * fence or a cached value with a HIGHER version, or, for "absent", any fence or value. Versions are below 2^53, so
     * Lua's double numbers compare them exactly.
     */
    static final RedisScript<Long> FILL = RedisScript.of("""
            local cur = redis.call('GET', KEYS[1])
            if cur then
              local fence = string.match(cur, '^__fence__:(%d+)$')
              if fence then
                if ARGV[2] == '' or tonumber(ARGV[2]) < tonumber(fence) then return 0 end
              elseif cur ~= '__absent__' then
                if ARGV[2] == '' then return 0 end
                local v = string.match(cur, '"version":(%d+)')
                if v and tonumber(ARGV[2]) < tonumber(v) then return 0 end
              end
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
            return 1
            """, Long.class);

    private final CacheTiers tiers;
    private final ObjectMapper json;
    private final EntitlementCacheProperties props;

    public EntitlementCache(CacheTiers tiers, ObjectMapper json, EntitlementCacheProperties props) {
        this.tiers = tiers;
        this.json = json;
        this.props = props;
    }

    public CacheLookup get(CacheTier tier, SourceStore store, String userId) {
        String raw = tiers.template(tier).opsForValue().get(key(store, userId));
        if (raw == null) {
            return new CacheLookup.Miss();
        }
        if (ABSENT.equals(raw)) {
            return new CacheLookup.NegativeHit();
        }
        if (raw.startsWith(FENCE)) {
            return new CacheLookup.Miss();   // written since the last fill: load the committed row
        }
        try {
            return new CacheLookup.Hit(json.readValue(raw, Entitlement.class));
        } catch (JsonProcessingException e) {
            // Corrupt or old-format value: treat as a miss; the caller's reload overwrites it.
            log.warn("Unreadable cache value for key {}, treating as miss", key(store, userId), e);
            return new CacheLookup.Miss();
        }
    }

    /** @return false if refused: the key holds a fence or a value of a newer version */
    public boolean put(CacheTier tier, SourceStore store, Entitlement e) {
        try {
            return fill(tier, key(store, e.userId()), json.writeValueAsString(e), Long.toString(e.version()),
                    Ttl.jittered(props.ttl(), props.jitter(), ThreadLocalRandom.current()));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("cannot serialize entitlement", ex);
        }
    }

    /**
     * Negative caching: remember "no row" briefly so unknown users do not hit the database every request. Refused if
     * anything was written for the user meanwhile (a fence or a value).
     */
    public boolean putAbsent(CacheTier tier, SourceStore store, String userId) {
        return fill(tier, key(store, userId), ABSENT, "",
                Ttl.jittered(props.negativeTtl(), props.jitter(), ThreadLocalRandom.current()));
    }

    private boolean fill(CacheTier tier, String key, String value, String version, Duration ttl) {
        Long done = tiers.template(tier).execute(FILL, List.of(key), value, version, Long.toString(ttl.toMillis()));
        return done != null && done == 1L;
    }

    /**
     * After a write of {@code version} commits: both namespaces get a fence (sweep after I3a, row 30) for one entry
     * TTL, so a read that loaded an older row before the commit cannot put it back; the first fill of this version or
     * newer replaces the fence.
     */
    public void fence(CacheTier tier, String userId, long version) {
        Duration ttl = props.ttl();
        StringRedisTemplate t = tiers.template(tier);
        t.opsForValue().set(key(SourceStore.POSTGRES, userId), FENCE + version, ttl);
        t.opsForValue().set(key(SourceStore.SCYLLA, userId), FENCE + version, ttl);
    }

    /**
     * Preferred after a write: delete, and let the next read reload the committed row (see Phase 4 notes). Both
     * namespaces, in one DEL: a write changes the user's entitlement whichever store their reads use.
     */
    public void evict(CacheTier tier, String userId) {
        tiers.template(tier).delete(List.of(key(SourceStore.POSTGRES, userId), key(SourceStore.SCYLLA, userId)));
    }

    static String key(SourceStore store, String userId) {
        return (store == SourceStore.SCYLLA ? SCYLLA_PREFIX : PREFIX) + userId;
    }
}
