package com.platform1.discount.budget;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * {@code budget_total - SUM(redemptions)} and each user's {@code SUM(redemptions)}, so losing Redis loses no money:
 * the next call rebuilds the state. In this mode {@code campaigns.budget_remaining} is NOT maintained (see ADR 0009).
 *
 * <p><b>Consistency gaps (documented, measured in S14 notes):</b> Redis persistence is asynchronous (AOF
 * everysec can drop about 1 s of writes on a crash). The spend and the durable redemption insert are two
 * writes, so a crash between them leaks budget (spent in Redis, never recorded) until the campaign is
 * reloaded. It leaks in the safe direction: under-spend, never overspend.
 *
 * <p>Keys use a hash tag {@code {campaignId}} so the campaign hash and all its user keys live in one Redis
 * Cluster slot, which a multi-key script requires.
 */
@Component
public class RedisBudgetLedger implements BudgetLedger {

    private static final long SPENT = 1, NOT_LOADED = -1, CAP_EXCEEDED = -2, INSUFFICIENT = -3;

    private final StringRedisTemplate redis;
    private final JdbcClient jdbc;
    private final RedisScript<Long> reserveScript = script("budget/reserve.lua");
    private final RedisScript<Long> loadScript = script("budget/load.lua");
    private final RedisScript<Long> releaseScript = script("budget/release.lua");

    public RedisBudgetLedger(StringRedisTemplate redis, JdbcClient jdbc) {
        this.redis = redis;
        this.jdbc = jdbc;
    }

    @Override
    public String name() {
        return "redis";
    }

    @Override
    public void reserve(String campaignId, String userId, BigDecimal amount) {
        long cents = Money.toCents(Money.requirePositiveCents(amount));
        long result = runReserve(campaignId, userId, cents);
        if (result == NOT_LOADED) {
            load(campaignId);                       // throws if the campaign is missing or not active
            result = runReserve(campaignId, userId, cents);
        }
        if (result == SPENT) {
            return;
        }
        if (result == CAP_EXCEEDED) {
            throw new BudgetRejectedException(RejectionReason.USER_CAP_EXCEEDED);
        }
        if (result == INSUFFICIENT) {
            throw new BudgetRejectedException(RejectionReason.INSUFFICIENT_BUDGET);
        }
        // Still not loaded after loading: someone invalidated it in between (for example, a pause). Treat as inactive.
        throw new BudgetRejectedException(RejectionReason.CAMPAIGN_NOT_ACTIVE);
    }

    @Override
    public void release(String campaignId, String userId, BigDecimal amount) {
        long cents = Money.toCents(Money.requirePositiveCents(amount));
        redis.execute(releaseScript, List.of(campaignKey(campaignId), userKey(campaignId, userId)), String.valueOf(cents));
    }

    @Override
    public BigDecimal remaining(String campaignId) {
        Object v = redis.opsForHash().get(campaignKey(campaignId), "remaining");
        return v == null ? BigDecimal.ZERO : new BigDecimal(v.toString()).movePointLeft(2);
    }

    /**
     * Drops the campaign's Redis state. MUST be called when a campaign is paused, ended or edited, because the
     * reserve script does not consult PostgreSQL. The next reserve call reloads it (and re-checks the status).
     */
    public void invalidate(String campaignId) {
        // SCAN, not KEYS: KEYS walks the whole keyspace in one blocking call and stalls every other client.
        List<String> keys = new ArrayList<>();
        keys.add(campaignKey(campaignId));   // delete the hash first-class: once it is gone, reserve reports "not loaded"
        try (var cursor = redis.scan(ScanOptions.scanOptions().match("budget:{" + campaignId + "}:u:*").count(500).build())) {
            cursor.forEachRemaining(keys::add);
        }
        redis.delete(keys);
    }

    private long runReserve(String campaignId, String userId, long cents) {
        Long r = redis.execute(reserveScript, List.of(campaignKey(campaignId), userKey(campaignId, userId)),
                String.valueOf(cents));
        return r == null ? NOT_LOADED : r;
    }

    private void load(String campaignId) {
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

        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>();
        keys.add(campaignKey(campaignId));
        args.add(String.valueOf(Money.toCents(remaining.setScale(2))));
        args.add(String.valueOf(Money.toCents(((BigDecimal) row.get("per_user_cap")).setScale(2))));
        jdbc.sql("SELECT user_id, SUM(amount) AS spent FROM redemptions WHERE campaign_id = :id GROUP BY user_id")
                .param("id", campaignId)
                .query((rs, i) -> {
                    keys.add(userKey(campaignId, rs.getString("user_id")));
                    args.add(String.valueOf(Money.toCents(rs.getBigDecimal("spent").setScale(2))));
                    return null;
                }).list();
        redis.execute(loadScript, keys, args.toArray());
    }

    static String campaignKey(String campaignId) {
        return "budget:{" + campaignId + "}";
    }

    static String userKey(String campaignId, String userId) {
        return "budget:{" + campaignId + "}:u:" + userId;
    }

    private static RedisScript<Long> script(String path) {
        DefaultRedisScript<Long> s = new DefaultRedisScript<>();
        s.setLocation(new ClassPathResource(path));
        s.setResultType(Long.class);
        return s; // executed via EVALSHA, falling back to EVAL on NOSCRIPT
    }
}
