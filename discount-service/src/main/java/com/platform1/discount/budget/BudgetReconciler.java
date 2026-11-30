package com.platform1.discount.budget;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Checks every minute that the active ledger agrees with the durable record, {@code redemptions} (I1 Phase 5 open
 * issue: drift would have gone unnoticed). The rules differ because the ledgers differ:
 * <ul>
 *   <li><b>sql:</b> {@code budget_remaining = budget_total - SUM(redemptions)} and each user's
 *       {@code user_campaign_spend.spent = SUM(their redemptions)}, exactly, in one REPEATABLE READ snapshot (both are
 *       written in the redemption's transaction, so any difference is a bug or a manual edit).</li>
 *   <li><b>redis:</b> for each loaded campaign, Redis's remaining must not EXCEED {@code budget_total -
 *       SUM(redemptions)}. PostgreSQL is read first: a spend reserved or committed between the two reads can only make
 *       Redis lower, never higher, so "higher" is never a race; it means budget that could be spent twice.</li>
 * </ul>
 * Reports only (a person decides): {@code budget.drift.campaigns{ledger}} and one log line per campaign.
 */
@Component
public class BudgetReconciler implements SmartLifecycle {

    static final Duration INTERVAL = Duration.ofMinutes(1);
    private static final Logger log = LoggerFactory.getLogger(BudgetReconciler.class);

    private final JdbcClient jdbc;
    private final RedisBudgetLedger redis;
    private final String ledger;
    private final TransactionTemplate snapshot;
    private final AtomicInteger drifting = new AtomicInteger();
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    public BudgetReconciler(JdbcClient jdbc, RedisBudgetLedger redis, BudgetProperties props,
                            PlatformTransactionManager txManager, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.ledger = props.ledger();
        this.snapshot = new TransactionTemplate(txManager);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshot.setReadOnly(true);
        Gauge.builder("budget.drift.campaigns", drifting, AtomicInteger::get).tag("ledger", ledger)
                .description("active campaigns whose ledger disagrees with the redemptions").register(metrics);
    }

    /** @return the drifting campaign IDs for {@code ledgerName} ("sql" or "redis"). Public for tests and operators. */
    public List<String> reconcileOnce(String ledgerName) {
        List<String> result = "redis".equals(ledgerName) ? redisDrift() : sqlDrift();
        result.forEach(c -> log.warn("budget drift ({} ledger): campaign {}", ledgerName, c));
        if (ledgerName.equals(ledger)) {
            drifting.set(result.size());
        }
        return result;
    }

    private List<String> sqlDrift() {
        return snapshot.execute(s -> jdbc.sql("""
                SELECT c.campaign_id FROM campaigns c
                  LEFT JOIN (SELECT campaign_id, SUM(amount) AS spent FROM redemptions GROUP BY campaign_id) r USING (campaign_id)
                 WHERE c.status = 'ACTIVE' AND c.budget_remaining <> c.budget_total - COALESCE(r.spent, 0)
                UNION
                SELECT u.campaign_id FROM user_campaign_spend u JOIN campaigns c USING (campaign_id)
                  LEFT JOIN (SELECT campaign_id, user_id, SUM(amount) AS spent FROM redemptions GROUP BY campaign_id, user_id) r
                         USING (campaign_id, user_id)
                 WHERE c.status = 'ACTIVE' AND u.spent <> COALESCE(r.spent, 0)
                ORDER BY 1""").query(String.class).list());
    }

    private List<String> redisDrift() {
        List<Map<String, Object>> durable = jdbc.sql("""
                SELECT c.campaign_id, c.budget_total - COALESCE((SELECT SUM(r.amount) FROM redemptions r
                                                                  WHERE r.campaign_id = c.campaign_id), 0) AS remaining
                  FROM campaigns c WHERE c.status = 'ACTIVE'""").query().listOfRows();   // PostgreSQL FIRST
        List<String> result = new ArrayList<>();
        for (Map<String, Object> row : durable) {
            String id = (String) row.get("campaign_id");
            if (redis.isLoaded(id) && redis.remaining(id).compareTo((BigDecimal) row.get("remaining")) > 0) {
                result.add(id);
            }
        }
        return result;
    }

    @Override
    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "budget-reconciler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                reconcileOnce(ledger);
            } catch (RuntimeException e) {   // an escaping exception would cancel every later run
                log.warn("budget reconciliation failed: {}", e.getMessage());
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
