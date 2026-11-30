package com.platform1.discount.migration.bench;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.ToolkitCommand;
import com.platform1.discount.migration.scylla.CqlMigrator;
import com.platform1.discount.migration.scylla.ScyllaProperties;
import com.platform1.discount.migration.seed.SeedProperties;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The proof-of-concept benchmark commands (Initiative 2, Phase 2). The population comes from {@code seed.*}, so pass
 * the same {@code --seed.as-of} as the PostgreSQL seed and every store holds the same rows.
 * <ul>
 *   <li>{@code bench-load}: creates the V1 schema in the CQL store at {@code bench.cql-contact-point} and loads it.</li>
 *   <li>{@code bench}: one open-model run against {@code bench.store}; prints one RESULT line.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
class BenchCommands {

    private static final Logger log = LoggerFactory.getLogger(BenchCommands.class);

    /**
     * The benchmark writes SYNTHETIC rows (bench-load) and, in scylla-lwt mode, rows WITHOUT {@code USING TIMESTAMP}
     * (a server-clock timestamp that beats every real version forever). It must never touch the migration's keyspace,
     * which holds the backfilled entitlements (open-issue sweep; the default bench keyspace used to be the same one).
     */
    static boolean refusedOnTheMigrationKeyspace(BenchProperties bench, ScyllaProperties scylla) {
        if (bench.keyspace().equals(scylla.keyspace())) {
            log.error("refused: bench.keyspace ({}) is the migration's keyspace (scylla.keyspace); the benchmark writes "
                    + "synthetic and unversioned rows. Use another keyspace, e.g. --bench.keyspace=bench", bench.keyspace());
            return true;
        }
        return false;
    }

    @Bean
    ToolkitCommand benchLoadCommand(BenchProperties bench, SeedProperties seed, Clock clock, ScyllaProperties scylla) {
        return command("bench-load", "load the synthetic population into a CQL store (Cassandra or ScyllaDB)", () -> {
            if (refusedOnTheMigrationKeyspace(bench, scylla)) {
                return ToolkitCommand.REFUSED;
            }
            SyntheticPopulation population = new SyntheticPopulation(seed.toParameters(clock));
            try (CqlSession session = CqlStoreClient.session(bench.contactPoint(), bench.cqlDatacenter())) {
                new CqlMigrator(session, bench.keyspace(), 1, bench.cqlDatacenter())
                        .migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, bench.keyspace()));
                long started = System.nanoTime();
                long rows = new BenchLoader().load(session, bench.keyspace(), population, bench.loadInFlight());
                long ms = Math.max(1, (System.nanoTime() - started) / 1_000_000);
                log.info("RESULT bench-load contactPoint={} rows={} ms={} rowsPerSecond={}",
                        bench.cqlContactPoint(), rows, ms, rows * 1000 / ms);
            }
            return ToolkitCommand.OK;
        });
    }

    @Bean
    ToolkitCommand benchCommand(BenchProperties bench, SeedProperties seed, Clock clock, DataSourceProperties datasource,
                                ScyllaProperties scylla) {
        return command("bench", "one open-model benchmark run; --bench.store=postgres|cassandra|scylla|scylla-lwt", () -> {
            if (!bench.store().equals("postgres") && refusedOnTheMigrationKeyspace(bench, scylla)) {
                return ToolkitCommand.REFUSED;
            }
            SyntheticPopulation population = new SyntheticPopulation(seed.toParameters(clock));
            ZipfKeys keys = new ZipfKeys(population);
            try (StoreClient client = client(bench, datasource)) {
                log.info("bench {} at {}/s: warmup {}, measure {}, read share {}, {} workers", client.name(),
                        bench.rate(), bench.warmup(), bench.duration(), bench.readShare(), bench.workers());
                OpenLoopRunner.Result result = new OpenLoopRunner().run(client, population, keys, bench.settings());
                log.info(result.line());
            }
            return ToolkitCommand.OK;
        });
    }

    static StoreClient client(BenchProperties bench, DataSourceProperties ds) {
        return switch (bench.store()) {
            case "postgres" -> new PostgresStoreClient(ds.getUrl(), ds.getUsername(), ds.getPassword(), bench.workers());
            case "scylla-lwt" -> new CqlStoreClient("scylla-lwt", bench.contactPoint(), bench.cqlDatacenter(),
                    bench.keyspace(), CqlStoreClient.Mode.LWT);
            default -> new CqlStoreClient(bench.store(), bench.contactPoint(), bench.cqlDatacenter(), bench.keyspace(),
                    CqlStoreClient.Mode.TIMESTAMP);
        };
    }

    private static ToolkitCommand command(String name, String description, java.util.function.IntSupplier body) {
        return new ToolkitCommand() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return description;
            }

            @Override
            public int run() {
                return body.getAsInt();
            }
        };
    }
}
