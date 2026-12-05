package com.platform1.discount.refresh.calibrate;

import com.platform1.discount.refresh.PipelineCommand;
import com.platform1.discount.refresh.plan.CostModelStore;
import com.platform1.discount.refresh.plan.UserCostReader;
import com.platform1.discount.refresh.process.ProcessProperties;
import com.platform1.discount.refresh.process.RangeProcessor;
import com.platform1.discount.refresh.process.RefreshRefusedException;
import java.time.Clock;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** {@code calibrate}: measures the processing cost per user and per order and stores the model. */
@Component
public class CalibrateCommand implements PipelineCommand {

    private static final Logger log = LoggerFactory.getLogger(CalibrateCommand.class);

    private final DataSource dataSource;
    private final CalibrateProperties calibrate;
    private final ProcessProperties process;
    private final Clock clock;

    public CalibrateCommand(DataSource dataSource, CalibrateProperties calibrate, ProcessProperties process, Clock clock) {
        this.dataSource = dataSource;
        this.calibrate = calibrate;
        this.process = process;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "calibrate";
    }

    @Override
    public String description() {
        return "measure the cost per user and per order on sample ranges (real, idempotent writes; OLD_ONLY only)";
    }

    @Override
    public int run() {
        CostCalibrator calibrator = new CostCalibrator(new UserCostReader(dataSource),
                new RangeProcessor(dataSource, process, clock, RangeProcessor.NO_CYCLE), new CostModelStore(dataSource));
        try {
            CostCalibrator.Calibration c = calibrator.calibrate(calibrate);
            log.info("RESULT calibrate model_id={} per_range_us={} per_user_us={} per_order_us={} r2={} samples={}",
                    c.model().modelId(), String.format("%.1f", c.fit().b0()), String.format("%.3f", c.fit().b1()),
                    String.format("%.4f", c.fit().b2()), String.format("%.4f", c.fit().rSquared()), c.samples().size());
            return OK;
        } catch (RefreshRefusedException e) {
            log.error("calibrate refused: {}", e.getMessage());
            return REFUSED;
        }
    }
}
