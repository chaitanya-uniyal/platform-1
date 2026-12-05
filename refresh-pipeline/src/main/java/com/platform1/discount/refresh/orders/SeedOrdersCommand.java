package com.platform1.discount.refresh.orders;

import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.refresh.PipelineCommand;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** {@code seed-orders}: writes the SYNTHETIC order history of the seeded population into refresh.order_history. */
@Component
public class SeedOrdersCommand implements PipelineCommand {

    private static final Logger log = LoggerFactory.getLogger(SeedOrdersCommand.class);

    private final SeedOrdersProperties properties;
    private final DataSource dataSource;

    public SeedOrdersCommand(SeedOrdersProperties properties, DataSource dataSource) {
        this.properties = properties;
        this.dataSource = dataSource;
    }

    @Override
    public String name() {
        return "seed-orders";
    }

    @Override
    public String description() {
        return "write the SYNTHETIC order history of the seeded users; --seed.as-of=... --seed.replace=true";
    }

    @Override
    public int run() {
        PopulationParameters parameters;
        try {
            parameters = properties.toParameters();
        } catch (IllegalArgumentException | NullPointerException e) {
            log.error("invalid seed parameters: {}", e.getMessage());
            return USAGE;
        }
        log.info("seeding the order history of {} (replace={})", parameters, properties.replace());
        try {
            OrderSeedReport r = new OrderHistorySeeder(dataSource).seed(new SyntheticPopulation(parameters), properties.replace());
            log.info("RESULT seed-orders users={} orders={} replaced={} copy_ms={} rows_per_s={} vacuum_ms={}",
                    r.users(), r.orders(), r.replacedRows(), r.copyTime().toMillis(), r.rowsPerSecond(),
                    r.vacuumTime().toMillis());
            return OK;
        } catch (OrderSeedRefusedException e) {
            log.error("seed-orders refused, nothing changed: {}", e.getMessage());
            return REFUSED;
        }
    }
}
