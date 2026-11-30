package com.platform1.discount.migration.seed;

import com.platform1.discount.migration.ToolkitCommand;
import java.time.Clock;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** {@code seed}: writes the synthetic population into PostgreSQL. */
@Component
public class SeedCommand implements ToolkitCommand {

    private static final Logger log = LoggerFactory.getLogger(SeedCommand.class);

    private final SeedProperties properties;
    private final DataSource dataSource;
    private final Clock clock;

    public SeedCommand(SeedProperties properties, DataSource dataSource, Clock clock) {
        this.properties = properties;
        this.dataSource = dataSource;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "seed";
    }

    @Override
    public String description() {
        return "write the SYNTHETIC entitlement population; --seed.users=N --seed.replace=true";
    }

    @Override
    public int run() {
        PopulationParameters parameters;
        try {
            parameters = properties.toParameters(clock);
        } catch (IllegalArgumentException | NullPointerException e) {
            log.error("invalid seed parameters: {}", e.getMessage());
            return USAGE;
        }
        log.info("seeding {} (replace={})", parameters, properties.replace());
        SyntheticPopulation population = new SyntheticPopulation(parameters);
        try {
            SeedReport report = new EntitlementSeeder(dataSource).seed(population, properties.replace());
            log.info("seed done: {} entitlements and {} known_users in {} ms ({} rows/s), {} replaced, vacuum {} ms",
                    report.entitlements(), report.knownUsers(), report.copyTime().toMillis(), report.rowsPerSecond(),
                    report.deletedEntitlements(), report.vacuumTime().toMillis());
            return OK;
        } catch (SeedRefusedException e) {
            log.error("seed refused, nothing changed: {}", e.getMessage());
            return REFUSED;
        }
    }
}
