package com.platform1.discount.budget;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Three things the Redis ledger cannot see by itself, checked every second (only when {@code budget.ledger=redis}):
 * <ol>
 *   <li><b>Eviction.</b> With any {@code maxmemory-policy} but {@code noeviction}, Redis may silently drop a budget key
 *       under memory pressure, and the next spend would reload it from PostgreSQL in the middle of a campaign. The
 *       ledger refuses spends (LEDGER_UNAVAILABLE, 503) until the policy is {@code noeviction}.</li>
 *   <li><b>A Redis restart.</b> An AOF/RDB restore can bring back budget that was already spent. Redis's
 *       {@code run_id} changes on every start; the last one seen is kept in Redis itself, so any instance (also one
 *       that was down) notices the change and invalidates every campaign, which then reloads from PostgreSQL.</li>
 *   <li><b>Campaign edits and pauses.</b> Nothing used to call {@code invalidate()} (there is no admin API). Every edit
 *       is now in {@code config_audit} (V11), so the guard follows that table and invalidates each changed campaign;
 *       a pause takes effect within about a second.</li>
 * </ol>
 */
@Component
@ConditionalOnProperty(name = "budget.ledger", havingValue = "redis")
public class RedisBudgetGuard implements SmartLifecycle {

    static final String RUN_ID_KEY = "budget:redis-run-id";
    static final Duration INTERVAL = Duration.ofSeconds(1);
    private static final Logger log = LoggerFactory.getLogger(RedisBudgetGuard.class);

    private final StringRedisTemplate redis;
    private final JdbcClient jdbc;
    private final RedisBudgetLedger ledger;
    private volatile boolean safe;
    private long lastAuditId = -1;
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    public RedisBudgetGuard(StringRedisTemplate redis, JdbcClient jdbc, RedisBudgetLedger ledger, MeterRegistry metrics) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.ledger = ledger;
        Gauge.builder("budget.redis.safe", this, g -> g.safe ? 1 : 0)
                .description("1 if Redis may hold budget keys (maxmemory-policy noeviction)").register(metrics);
    }

    /** One round of the three checks. Package-private for tests. */
    synchronized void check() {
        String policy = configGet("maxmemory-policy");
        safe = "noeviction".equals(policy);
        ledger.setUnsafe(safe ? null : "Redis maxmemory-policy is " + policy + ", not noeviction: budget keys could be evicted");

        String runId = info("server").getProperty("run_id");
        String seen = redis.opsForValue().get(RUN_ID_KEY);
        if (runId != null && !runId.equals(seen)) {
            List<String> all = jdbc.sql("SELECT campaign_id FROM campaigns").query(String.class).list();
            all.forEach(ledger::invalidate);
            redis.opsForValue().set(RUN_ID_KEY, runId);   // only after every campaign was invalidated
            log.warn("Redis run_id {} (last seen {}): Redis restarted or was replaced; invalidated {} campaigns", runId, seen, all.size());
        }

        if (lastAuditId < 0) {   // start from now: earlier edits were loaded fresh anyway
            lastAuditId = jdbc.sql("SELECT COALESCE(max(audit_id), 0) FROM config_audit").query(Long.class).single();
            return;
        }
        for (var row : jdbc.sql("""
                        SELECT audit_id, operation, COALESCE(new_row ->> 'campaign_id', old_row ->> 'campaign_id') AS campaign_id
                          FROM config_audit WHERE audit_id > :last AND table_name = 'campaigns' ORDER BY audit_id""")
                .param("last", lastAuditId).query().listOfRows()) {
            if ("TRUNCATE".equals(row.get("operation"))) {
                jdbc.sql("SELECT campaign_id FROM campaigns").query(String.class).list().forEach(ledger::invalidate);
            } else {
                ledger.invalidate((String) row.get("campaign_id"));
                log.info("campaign {} changed ({}): invalidated", row.get("campaign_id"), row.get("operation"));
            }
        }
        lastAuditId = Math.max(lastAuditId, jdbc.sql("SELECT COALESCE(max(audit_id), 0) FROM config_audit")
                .query(Long.class).single());
    }

    private String configGet(String parameter) {
        Properties p = redis.execute((RedisCallback<Properties>) c -> c.serverCommands().getConfig(parameter));
        return p == null ? null : p.getProperty(parameter);
    }

    private Properties info(String section) {
        Properties p = redis.execute((RedisCallback<Properties>) c -> c.serverCommands().info(section));
        return p == null ? new Properties() : p;
    }

    @Override
    public void start() {
        try {
            check();   // before the first request where possible
        } catch (RuntimeException e) {
            log.warn("first Redis budget check failed: {}", e.getMessage());
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "redis-budget-guard");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                check();
            } catch (RuntimeException e) {   // an escaping exception would cancel every later run
                log.warn("Redis budget check failed: {}", e.getMessage());
            }
        }, INTERVAL.toMillis(), INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        scheduler.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
