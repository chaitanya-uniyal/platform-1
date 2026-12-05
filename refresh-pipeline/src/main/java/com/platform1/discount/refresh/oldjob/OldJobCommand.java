package com.platform1.discount.refresh.oldjob;

import com.platform1.discount.refresh.PipelineCommand;
import java.time.Clock;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** {@code old-job}: the old refresh job (the baseline), one pass over every user. */
@Component
public class OldJobCommand implements PipelineCommand {

    private static final Logger log = LoggerFactory.getLogger(OldJobCommand.class);

    private final DataSource dataSource;
    private final OldJobProperties properties;
    private final Clock clock;

    public OldJobCommand(DataSource dataSource, OldJobProperties properties, Clock clock) {
        this.dataSource = dataSource;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "old-job";
    }

    @Override
    public String description() {
        return "the OLD refresh job (baseline): one pass, no checkpoint, no rate limit";
    }

    @Override
    public int run() {
        log.info("old-job starting: {} (no checkpoint: this run starts from the first user)", properties);
        try {
            OldJobReport r = new OldRefreshJob(dataSource, properties, clock).run();
            log.info("RESULT old-job users={} orders={} written={} skipped_newer={} duration_ms={} users_per_s={}",
                    r.users(), r.orders(), r.written(), r.skippedNewer(), r.duration().toMillis(), r.usersPerSecond());
            return OK;
        } catch (OldJobRefusedException e) {
            log.error("old-job refused: {}", e.getMessage());
            return REFUSED;
        }
    }
}
