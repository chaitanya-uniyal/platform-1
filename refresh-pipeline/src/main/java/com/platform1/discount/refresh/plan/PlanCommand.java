package com.platform1.discount.refresh.plan;

import com.platform1.discount.refresh.PipelineCommand;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** {@code plan}: cuts the key space into shards (by the latest cost model, or by user count) and stores the plan. */
@Component
public class PlanCommand implements PipelineCommand {

    private static final Logger log = LoggerFactory.getLogger(PlanCommand.class);
    private static final String CHECK_VIOLATION = "23514";

    private final DataSource dataSource;
    private final PlanProperties properties;

    public PlanCommand(DataSource dataSource, PlanProperties properties) {
        this.dataSource = dataSource;
        this.properties = properties;
    }

    @Override
    public String name() {
        return "plan";
    }

    @Override
    public String description() {
        return "cut the users into shards of equal measured cost; --plan.shards=64 --plan.strategy=COST|EQUAL_USERS "
                + "[--plan.from-key=K --plan.to-key=K] [--plan.dry-run=true]";
    }

    @Override
    public int run() {
        if (properties.strategy() == null || properties.shards() < 1) {
            log.error("plan.strategy must be COST or EQUAL_USERS and plan.shards >= 1, got {}", properties);
            return USAGE;
        }
        Optional<CostModel> latest = new CostModelStore(dataSource).latest();
        if (latest.isEmpty()) {
            log.error("plan refused: no cost model in refresh.cost_models; run calibrate first");
            return REFUSED;
        }
        CostModel model = latest.get();
        long started = System.nanoTime();
        KeyRange range = properties.range();
        UserCostReader reader = new UserCostReader(dataSource, range);
        UserCostReader.Totals totals = reader.totals();
        double target = ShardPlanner.targetFor(properties.strategy(), model, totals.users(), totals.orders(),
                properties.shards());
        List<ShardSpec> shards = reader.withUsers(it -> ShardPlanner.plan(it, model, properties.strategy(), target,
                range));
        long cycleId;
        try {
            cycleId = new PlanStore(dataSource).save(properties.strategy(), target, model, totals, shards, range,
                    properties.dryRun());
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof SQLException sql && CHECK_VIOLATION.equals(sql.getSQLState())) {
                log.error("plan refused: {} (a slice's from-key must sort before its to-key)", sql.getMessage());
                return USAGE;
            }
            throw e;
        }
        long planMillis = (System.nanoTime() - started) / 1_000_000;

        PlanSummary all = PlanSummary.of(shards, s -> s.estCostMicros() / 1_000);
        List<ShardSpec> single = shards.stream().filter(s -> s.users() == 1).toList();
        for (ShardSpec s : single) {
            log.info("single-user shard {}: [{}, {}) orders={} est_ms={}", s.shardNo(), s.startKey(), s.endKey(),
                    s.orders(), String.format("%.0f", s.estCostMicros() / 1_000));
        }
        log.info("RESULT plan cycle_id={} mode={} range={} strategy={} model_id={} users={} orders={} target={} "
                        + "est_ms {} single_user_shards={} est_total_ms={} plan_ms={}",
                cycleId, properties.dryRun() ? "DRY_RUN" : "WRITE", range, properties.strategy(), model.modelId(), totals.users(), totals.orders(),
                String.format("%.0f", target), all, single.size(),
                String.format("%.0f", PlanSummary.total(shards, ShardSpec::estCostMicros) / 1_000), planMillis);
        return OK;
    }
}
