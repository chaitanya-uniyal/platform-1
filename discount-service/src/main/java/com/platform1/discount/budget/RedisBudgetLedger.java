package com.platform1.discount.budget;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Option B: a Redis Lua script checks the per-user cap and the campaign budget and decrements both in one
 * atomic step (Redis executes a script without interleaving other commands). No row locks, so no
 * per-campaign serialization in PostgreSQL.
 *
 * <p><b>Source of truth.</b> While a campaign is loaded, Redis is the authority for "remaining". The durable
 * record is the {@code redemptions} table in PostgreSQL. A campaign is loaded on first use from
 * {@code budget_total - SUM(redemptions)} and each user's {@code SUM(redemptions)}. In this mode
 * {@code campaigns.budget_remaining} is NOT maintained (ADR 0009).
 *
 * <p><b>Fencing (added after review wf_7226a8fd-3fc).</b> {@code budget:{c}:gen} is a generation counter that
 * {@link #invalidate} bumps and never deletes. A loader records the generation before reading PostgreSQL and
 * {@code load.lua} refuses to install state if the generation moved meanwhile, so a loader that read before a
 * pause cannot undo it. The loaded hash stores {@code epoch = gen}; {@code reserve} returns it; {@code release}
 * only credits the same epoch, so compensation after a reload cannot invent budget.
 *
 * <p><b>In-flight reservations (open-issue sweep).</b> A reload counts COMMITTED redemptions; a reservation whose
 * transaction had not committed yet used to be forgotten, and if it then committed, the campaign overspent by the
 * amount in flight. Now {@code reserve.lua} also records each spend in {@code budget:{c}:inflight} (reservation ID =
 * idempotency key, expiry = now + {@code budget.inflight-ttl}), and a reload subtracts every live entry that is NOT
 * among the committed redemptions of the same REPEATABLE READ snapshot as its SUM: each spend is counted exactly once,
 * in the SUM if it committed before the snapshot, as in flight otherwise. Release removes the entry; a crash leaves it
 * until it expires (an under-spend, the safe direction). This holds as long as the redemption transaction (bounded by
 * {@code budget.redemption-timeout}) ends before its entry expires, which start-up checks.
 *
 * <p><b>Still open:</b> losing Redis itself loses the in-flight entries with everything else; a reservation that then
 * commits can still overspend by its amount. A stale AOF/RDB restore can resurrect spent budget, so after any Redis
 * restart every campaign must be invalidated.
 *
 * <p>Keys use a hash tag {@code {campaignId}} so all of a campaign's keys live in one Redis Cluster slot, which a
 * multi-key script requires.
 */
@Component
public class RedisBudgetLedger implements BudgetLedger {

    private static final Logger log = LoggerFactory.getLogger(RedisBudgetLedger.class);
    private static final long SPENT = 1, NOT_LOADED = -1, CAP_EXCEEDED = -2, INSUFFICIENT = -3, STALE_LOAD = -5;
    private static final int MAX_LOAD_ATTEMPTS = 3;

    private final StringRedisTemplate redis;
    private final JdbcClient jdbc;
    private final TransactionTemplate snapshot;
    private final long inflightTtlMs;
    private final RedisScript<Long> loadUsersScript = script("budget/loadusers.lua", Long.class);
    /** Set by {@link RedisBudgetGuard} while Redis cannot be trusted with budget keys; null when it can. */
    private volatile String unsafeReason;
    /** User spend keys sent per script call when loading a campaign (one huge EVAL would block Redis). */
    static final int USER_BATCH = 1000;
    private final RedisScript<List> reserveScript = script("budget/reserve.lua", List.class);
    private final RedisScript<Long> loadScript = script("budget/load.lua", Long.class);
    private final RedisScript<Long> releaseScript = script("budget/release.lua", Long.class);

    public RedisBudgetLedger(StringRedisTemplate redis, JdbcClient jdbc, PlatformTransactionManager txManager,
                             BudgetProperties props) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.snapshot = new TransactionTemplate(txManager);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);   // one snapshot for every query
        this.snapshot.setReadOnly(true);
        this.inflightTtlMs = props.inflightTtl().toMillis();
    }

    @Override
    public String name() {
        return "redis";
    }

    @Override
    public void prepare(String campaignId) {
        if (!Boolean.TRUE.equals(redis.hasKey(campaignKey(campaignId)))) {
            load(campaignId);
        }
    }

    @Override
    public long reserve(String campaignId, String userId, BigDecimal amount, String reservationId) {
        long cents = Money.toCents(Money.requirePositiveCents(amount));
        if (unsafeReason != null) {
            throw new BudgetRejectedException(RejectionReason.LEDGER_UNAVAILABLE);
        }
        for (int attempt = 0; attempt < MAX_LOAD_ATTEMPTS; attempt++) {
            List<?> r = redis.execute(reserveScript, List.of(campaignKey(campaignId), userKey(campaignId, userId),
                            inflightKey(campaignId), inflightDetailsKey(campaignId)),
                    String.valueOf(cents), reservationId, String.valueOf(inflightTtlMs));
            long code = r == null ? NOT_LOADED : ((Number) r.get(0)).longValue();
            if (code == SPENT) {
                return ((Number) r.get(1)).longValue();
            }
            if (code == CAP_EXCEEDED) {
                throw new BudgetRejectedException(RejectionReason.USER_CAP_EXCEEDED);
            }
            if (code == INSUFFICIENT) {
                throw new BudgetRejectedException(RejectionReason.INSUFFICIENT_BUDGET);
            }
            // NOT_LOADED. Normally prepare() already loaded it. If an invalidate happened in between and we are inside the
            // caller's transaction, this load also counts the caller's own uncommitted redemption: an under-spend
            // (safe direction), never an overspend. Throws if the campaign is missing or not active.
            load(campaignId);
        }
        // Invalidated repeatedly while we tried to load (for example, a pause in progress): refuse rather than spin.
        log.warn("Campaign {} could not be loaded after {} attempts", campaignId, MAX_LOAD_ATTEMPTS);
        throw new BudgetRejectedException(RejectionReason.CAMPAIGN_NOT_ACTIVE);
    }

    @Override
    public void release(String campaignId, String userId, BigDecimal amount, long token, String reservationId) {
        long cents = Money.toCents(Money.requirePositiveCents(amount));
        redis.execute(releaseScript, List.of(campaignKey(campaignId), userKey(campaignId, userId),
                        inflightKey(campaignId), inflightDetailsKey(campaignId)),
                String.valueOf(cents), String.valueOf(token), reservationId == null ? "" : reservationId);
    }

    /** {@link RedisBudgetGuard}: refuse spends (LEDGER_UNAVAILABLE) while {@code reason} holds; null clears it. */
    void setUnsafe(String reason) {
        if (reason != null && unsafeReason == null) {
            log.error("Redis budget ledger refuses spends: {}", reason);
        } else if (reason == null && unsafeReason != null) {
            log.info("Redis budget ledger accepts spends again");
        }
        unsafeReason = reason;
    }

    boolean isLoaded(String campaignId) {
        return Boolean.TRUE.equals(redis.hasKey(campaignKey(campaignId)));
    }

    @Override
    public BigDecimal remaining(String campaignId) {
        Object v = redis.opsForHash().get(campaignKey(campaignId), "remaining");
        return v == null ? BigDecimal.ZERO : new BigDecimal(v.toString()).movePointLeft(2);
    }

    /**
     * Drops the campaign's Redis state. MUST be called when a campaign is paused, ended or edited (and for every
     * campaign after a Redis restart), because the reserve script never reads PostgreSQL. Bumps the generation
     * FIRST, so any loader that read PostgreSQL before this call is refused by load.lua.
     */
    public void invalidate(String campaignId) {
        redis.opsForValue().increment(genKey(campaignId));
        // SCAN, not KEYS: KEYS walks the whole keyspace in one blocking call and stalls every other client.
        List<String> keys = new ArrayList<>();
        keys.add(campaignKey(campaignId));
        try (var cursor = redis.scan(ScanOptions.scanOptions().match("budget:{" + campaignId + "}:u:*").count(500).build())) {
            cursor.forEachRemaining(keys::add);
        }
        redis.delete(keys); // one DEL: the hash and the user keys disappear together
    }

    /** One consistent read of PostgreSQL for a load. */
    private record Durable(String status, BigDecimal total, BigDecimal cap, BigDecimal spent, Map<String, BigDecimal> byUser,
                           Set<String> committed) {
    }

    private void load(String campaignId) {
        long observedGen = currentGen(campaignId); // must be read BEFORE PostgreSQL
        // In flight now. While the campaign is not loaded no reserve can add an entry (it needs the hash), so this can
        // only shrink before load.lua runs; an entry released meanwhile is subtracted anyway (an under-spend).
        Map<String, String[]> inflight = liveInflight(campaignId);
        Durable d = snapshot.execute(status -> readDurable(campaignId, inflight.keySet()));
        if (!"ACTIVE".equals(d.status())) {
            throw new BudgetRejectedException(RejectionReason.CAMPAIGN_NOT_ACTIVE);
        }
        long remainingCents = Money.toCents(d.total().subtract(d.spent()).setScale(2));
        Map<String, Long> spentByUser = new HashMap<>();
        d.byUser().forEach((user, amount) -> spentByUser.put(user, Money.toCents(amount.setScale(2))));
        long pending = 0;
        for (Map.Entry<String, String[]> e : inflight.entrySet()) {
            if (!d.committed().contains(e.getKey())) {           // committed ones are already in the SUM
                long cents = Long.parseLong(e.getValue()[1]);
                pending += cents;
                spentByUser.merge(e.getValue()[0], cents, Long::sum);
            }
        }
        if (pending > 0) {
            log.info("campaign {}: reload subtracts {} cents still in flight", campaignId, pending);
        }
        List<String> userKeys = new ArrayList<>();
        List<String> spent = new ArrayList<>();
        spentByUser.forEach((user, cents) -> {
            userKeys.add(userKey(campaignId, user));
            spent.add(String.valueOf(cents));
        });
        // Large campaigns: the user keys go first, in batches (the hash does not exist yet, so no spend can run), and
        // the final script installs the hash alone. Every batch re-checks the generation (an invalidate stops it).
        boolean batched = userKeys.size() > USER_BATCH;
        if (batched) {
            for (int from = 0; from < userKeys.size(); from += USER_BATCH) {
                int to = Math.min(userKeys.size(), from + USER_BATCH);
                if (!loadUsers(campaignId, observedGen, userKeys.subList(from, to), spent.subList(from, to))) {
                    return;   // stale or already loaded by another instance: the caller's retry reloads
                }
            }
        }
        tryLoad(campaignId, observedGen, remainingCents - pending, Money.toCents(d.cap().setScale(2)),
                batched ? List.of() : userKeys, batched ? List.of() : spent);
    }

    private Durable readDurable(String campaignId, Set<String> inflightIds) {
        Map<String, Object> row = jdbc.sql("""
                        SELECT c.status, c.budget_total, c.per_user_cap,
                               COALESCE((SELECT SUM(r.amount) FROM redemptions r WHERE r.campaign_id = c.campaign_id), 0) AS spent
                          FROM campaigns c WHERE c.campaign_id = :id""")
                .param("id", campaignId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new BudgetRejectedException(RejectionReason.CAMPAIGN_NOT_FOUND));
        Map<String, BigDecimal> byUser = new HashMap<>();
        jdbc.sql("SELECT user_id, SUM(amount) AS spent FROM redemptions WHERE campaign_id = :id GROUP BY user_id")
                .param("id", campaignId)
                .query((rs, i) -> byUser.put(rs.getString("user_id"), rs.getBigDecimal("spent"))).list();
        Set<String> committed = new HashSet<>();
        if (!inflightIds.isEmpty()) {
            jdbc.sql("SELECT idempotency_key FROM redemptions WHERE campaign_id = :id AND idempotency_key IN (:keys)")
                    .param("id", campaignId).param("keys", List.copyOf(inflightIds))
                    .query((rs, i) -> committed.add(rs.getString(1))).list();
        }
        return new Durable((String) row.get("status"), (BigDecimal) row.get("budget_total"),
                (BigDecimal) row.get("per_user_cap"), (BigDecimal) row.get("spent"), byUser, committed);
    }

    /** Unexpired in-flight reservations (ID -> {user, cents}); expired ones are removed on the way. */
    Map<String, String[]> liveInflight(String campaignId) {
        long now = redisTimeMillis();
        String set = inflightKey(campaignId);
        String details = inflightDetailsKey(campaignId);
        Set<String> expired = redis.opsForZSet().rangeByScore(set, Double.NEGATIVE_INFINITY, now);
        if (expired != null && !expired.isEmpty()) {
            redis.opsForHash().delete(details, expired.toArray());
            redis.opsForZSet().removeRangeByScore(set, Double.NEGATIVE_INFINITY, now);
        }
        Set<String> live = redis.opsForZSet().rangeByScore(set, now, Double.POSITIVE_INFINITY);
        Map<String, String[]> result = new HashMap<>();
        if (live == null || live.isEmpty()) {
            return result;
        }
        List<String> ids = new ArrayList<>(live);
        List<Object> values = redis.opsForHash().multiGet(details, new ArrayList<>(ids));
        for (int i = 0; i < ids.size(); i++) {
            if (values.get(i) != null) {
                result.put(ids.get(i), values.get(i).toString().split("\n", 2));
            }
        }
        return result;
    }

    private long redisTimeMillis() {
        Long t = redis.execute((RedisCallback<Long>) c -> c.serverCommands().time());
        return t == null ? System.currentTimeMillis() : t;
    }

    private boolean loadUsers(String campaignId, long observedGen, List<String> userKeys, List<String> spentCents) {
        List<String> keys = new ArrayList<>();
        keys.add(campaignKey(campaignId));
        keys.add(genKey(campaignId));
        keys.addAll(userKeys);
        List<String> args = new ArrayList<>();
        args.add(String.valueOf(observedGen));
        args.addAll(spentCents);
        Long result = redis.execute(loadUsersScript, keys, args.toArray());
        return result != null && result == 1;
    }

    /** @return false if refused as stale (the generation moved after {@code observedGen} was read). Package-private for tests. */
    boolean tryLoad(String campaignId, long observedGen, long remainingCents, long capCents,
                    List<String> userKeys, List<String> spentCents) {
        List<String> keys = new ArrayList<>();
        keys.add(campaignKey(campaignId));
        keys.add(genKey(campaignId));
        keys.addAll(userKeys);
        List<String> args = new ArrayList<>();
        args.add(String.valueOf(remainingCents));
        args.add(String.valueOf(capCents));
        args.add(String.valueOf(observedGen));
        args.addAll(spentCents);
        Long result = redis.execute(loadScript, keys, args.toArray());
        return result == null || result != STALE_LOAD;
    }

    long currentGen(String campaignId) {
        String g = redis.opsForValue().get(genKey(campaignId));
        return g == null ? 0 : Long.parseLong(g);
    }

    static String campaignKey(String campaignId) {
        return "budget:{" + campaignId + "}";
    }

    static String userKey(String campaignId, String userId) {
        return "budget:{" + campaignId + "}:u:" + userId;
    }

    static String inflightKey(String campaignId) {
        return "budget:{" + campaignId + "}:inflight";
    }

    static String inflightDetailsKey(String campaignId) {
        return "budget:{" + campaignId + "}:inflight:d";
    }

    static String genKey(String campaignId) {
        return "budget:{" + campaignId + "}:gen";
    }

    private static <T> RedisScript<T> script(String path, Class<T> type) {
        DefaultRedisScript<T> s = new DefaultRedisScript<>();
        s.setLocation(new ClassPathResource(path));
        s.setResultType(type);
        return s; // executed via EVALSHA, falling back to EVAL on NOSCRIPT
    }
}
