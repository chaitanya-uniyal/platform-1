package com.platform1.discount.budget;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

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
 * <p><b>Known limitation (not closable in this design, ADR 0009):</b> the rebuild counts only COMMITTED
 * redemptions. Reservations in flight at the moment of an invalidate or a Redis loss are forgotten, and if they then
 * commit, the campaign can overspend by at most the amount that was in flight at that instant. Closing it needs a
 * reservation-record-first design (a committed PENDING row before the Redis spend). A stale AOF/RDB restore can also
 * resurrect spent budget, so after any Redis restart every campaign must be invalidated (runbook item).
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
    private final RedisScript<List> reserveScript = script("budget/reserve.lua", List.class);
    private final RedisScript<Long> loadScript = script("budget/load.lua", Long.class);
    private final RedisScript<Long> releaseScript = script("budget/release.lua", Long.class);

    public RedisBudgetLedger(StringRedisTemplate redis, JdbcClient jdbc) {
        this.redis = redis;
        this.jdbc = jdbc;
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
    public long reserve(String campaignId, String userId, BigDecimal amount) {
        long cents = Money.toCents(Money.requirePositiveCents(amount));
        for (int attempt = 0; attempt < MAX_LOAD_ATTEMPTS; attempt++) {
            List<?> r = redis.execute(reserveScript, List.of(campaignKey(campaignId), userKey(campaignId, userId)),
                    String.valueOf(cents));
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
    public void release(String campaignId, String userId, BigDecimal amount, long token) {
        long cents = Money.toCents(Money.requirePositiveCents(amount));
        redis.execute(releaseScript, List.of(campaignKey(campaignId), userKey(campaignId, userId)),
                String.valueOf(cents), String.valueOf(token));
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

    private void load(String campaignId) {
        long observedGen = currentGen(campaignId); // must be read BEFORE PostgreSQL
        Map<String, Object> row = jdbc.sql("""
                        SELECT c.status, c.budget_total, c.per_user_cap,
                               COALESCE((SELECT SUM(r.amount) FROM redemptions r WHERE r.campaign_id = c.campaign_id), 0) AS spent
                          FROM campaigns c WHERE c.campaign_id = :id""")
                .param("id", campaignId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new BudgetRejectedException(RejectionReason.CAMPAIGN_NOT_FOUND));
        if (!"ACTIVE".equals(row.get("status"))) {
            throw new BudgetRejectedException(RejectionReason.CAMPAIGN_NOT_ACTIVE);
        }
        BigDecimal remaining = ((BigDecimal) row.get("budget_total")).subtract((BigDecimal) row.get("spent"));
        List<String> userKeys = new ArrayList<>();
        List<String> spent = new ArrayList<>();
        jdbc.sql("SELECT user_id, SUM(amount) AS spent FROM redemptions WHERE campaign_id = :id GROUP BY user_id")
                .param("id", campaignId)
                .query((rs, i) -> {
                    userKeys.add(userKey(campaignId, rs.getString("user_id")));
                    spent.add(String.valueOf(Money.toCents(rs.getBigDecimal("spent").setScale(2))));
                    return null;
                }).list();
        tryLoad(campaignId, observedGen, Money.toCents(remaining.setScale(2)),
                Money.toCents(((BigDecimal) row.get("per_user_cap")).setScale(2)), userKeys, spent);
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
