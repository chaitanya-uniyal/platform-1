package com.platform1.discount.refresh.plan;

import com.platform1.discount.refresh.PipelineCommand;
import com.platform1.discount.refresh.process.ProcessProperties;
import com.platform1.discount.refresh.process.RangeProcessor;
import com.platform1.discount.refresh.process.RangeResult;
import com.platform1.discount.refresh.process.RefreshRefusedException;
import java.time.Clock;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code measure-plan}: runs every shard of a plan in ONE process, one after another, and records what each really
 * cost. It answers "are the shards of this plan really equal work?" and "does the model predict them?". It is not the
 * pipeline (no leases, no parallelism: Phase 3); its W-worker numbers are an LPT simulation from the measured times.
 */
@Component
public class MeasurePlanCommand implements PipelineCommand {

    private static final Logger log = LoggerFactory.getLogger(MeasurePlanCommand.class);
    private static final int[] WORKERS = {1, 2, 4, 8, 16};

    private final DataSource dataSource;
    private final PlanProperties plan;
    private final ProcessProperties process;
    private final Clock clock;

    public MeasurePlanCommand(DataSource dataSource, PlanProperties plan, ProcessProperties process, Clock clock) {
        this.dataSource = dataSource;
        this.plan = plan;
        this.process = process;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "measure-plan";
    }

    @Override
    public String description() {
        return "run every shard of a plan in order and record its real cost; --plan.cycle-id=N (OLD_ONLY only)";
    }

    @Override
    public int run() {
        PlanStore store = new PlanStore(dataSource);
        List<ShardSpec> shards = store.shards(plan.cycleId());
        if (shards.isEmpty()) {
            log.error("measure-plan: no plan with cycle_id {} (--plan.cycle-id=N)", plan.cycleId());
            return USAGE;
        }
        RangeProcessor processor = new RangeProcessor(dataSource, process, clock, plan.cycleId());
        double[] measured = new double[shards.size()];
        try {
            for (int i = 0; i < shards.size(); i++) {
                ShardSpec s = shards.get(i);
                RangeResult r = processor.process(s.startKey(), s.endKey());
                long ms = r.totalNanos() / 1_000_000;
                measured[i] = r.totalNanos() / 1e6;
                store.recordMeasurement(plan.cycleId(), s.shardNo(), ms, r.users(), r.orders());
                log.info("SHARD cycle={} shard={} users={} orders={} est_ms={} measured_ms={}", plan.cycleId(),
                        s.shardNo(), r.users(), r.orders(), String.format("%.0f", s.estCostMicros() / 1_000), ms);
            }
        } catch (RefreshRefusedException e) {
            log.error("measure-plan refused: {}", e.getMessage());
            return REFUSED;
        }
        double estimated = PlanSummary.total(shards, ShardSpec::estCostMicros) / 1_000;
        double total = 0;
        for (double m : measured) {
            total += m;
        }
        PlanSummary spread = PlanSummary.of(java.util.Arrays.stream(measured).boxed().toList(), Double::doubleValue);
        StringBuilder simulated = new StringBuilder();
        for (int w : WORKERS) {
            simulated.append(String.format(" w%d=%.0f(bound %.0f)", w, Makespan.lpt(measured, w),
                    Makespan.lowerBound(measured, w)));
        }
        log.info("RESULT measure-plan cycle_id={} measured_ms {} total_ms={} est_total_ms={} measured/est={}",
                plan.cycleId(), spread, String.format("%.0f", total), String.format("%.0f", estimated),
                String.format("%.3f", total / estimated));
        log.info("RESULT simulated-makespan-ms (LPT from measured shard times, NOT measured workers):{}", simulated);
        return OK;
    }
}
