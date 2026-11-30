package com.platform1.discount.migration;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * A real PostgreSQL (the same image as discount-service's tests and infra/docker-compose.yml) with the schema built
 * by discount-service's own Flyway migrations, so the toolkit is tested against the tables it will meet.
 */
public final class TestDatabase {

    /** Relative to the module directory, where Surefire and Failsafe run. */
    static final String MIGRATIONS = "filesystem:../discount-service/src/main/resources/db/migration";

    private TestDatabase() {
    }

    @SuppressWarnings("resource") // closed by the caller (or by Testcontainers' reaper at JVM exit)
    public static PostgreSQLContainer<?> startMigrated() {
        PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations(MIGRATIONS)
                // As discount-service's application.yml: a transactional lock deadlocks CREATE INDEX CONCURRENTLY (V9).
                .configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false"))
                .failOnMissingLocations(true)
                .load()
                .migrate();
        return postgres;
    }

    public static DataSource dataSource(PostgreSQLContainer<?> postgres) {
        return dataSource(postgres.getJdbcUrl(), postgres);
    }

    public static DataSource dataSource(String jdbcUrl, PostgreSQLContainer<?> postgres) {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(jdbcUrl);
        ds.setUser(postgres.getUsername());
        ds.setPassword(postgres.getPassword());
        return ds;
    }
}
