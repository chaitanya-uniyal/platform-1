package com.platform1.discount.refresh;

import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * One real PostgreSQL for the module's integration tests (the image of infra/docker-compose.yml), started once per JVM,
 * with discount-service's own migrations (entitlements, known_users, ...) and then this module's (schema refresh), so
 * the pipeline is tested against the tables it will meet. Each test cleans the rows it uses.
 */
public final class TestDatabase {

    /** Relative to the module directory, where Surefire and Failsafe run. */
    static final String SERVICE_MIGRATIONS = "filesystem:../discount-service/src/main/resources/db/migration";

    private static PostgreSQLContainer<?> postgres;

    private TestDatabase() {
    }

    @SuppressWarnings("resource") // stopped by Testcontainers' reaper at JVM exit
    public static synchronized PostgreSQLContainer<?> postgres() {
        if (postgres == null) {
            PostgreSQLContainer<?> started = new PostgreSQLContainer<>("postgres:16-alpine");
            started.start();
            Flyway.configure()
                    .dataSource(started.getJdbcUrl(), started.getUsername(), started.getPassword())
                    .locations(SERVICE_MIGRATIONS)
                    // As discount-service's application.yml: a transactional lock deadlocks CREATE INDEX CONCURRENTLY (V9).
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                    .failOnMissingLocations(true)
                    .load()
                    .migrate();
            // As this module's application.yml (spring.flyway.*): its own schema and history table.
            Flyway.configure()
                    .dataSource(started.getJdbcUrl(), started.getUsername(), started.getPassword())
                    .schemas("refresh")
                    .locations("classpath:db/refresh")
                    .load()
                    .migrate();
            postgres = started;
        }
        return postgres;
    }

    public static DataSource dataSource() {
        PostgreSQLContainer<?> pg = postgres();
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(pg.getJdbcUrl());
        ds.setUser(pg.getUsername());
        ds.setPassword(pg.getPassword());
        return ds;
    }
}
