package com.platform1.discount.refresh.oldjob;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.refresh.PipelineCommand;
import com.platform1.discount.refresh.RefreshPipelineApplication;
import com.platform1.discount.refresh.TestDatabase;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.testcontainers.containers.PostgreSQLContainer;

class OldJobCommandIT {

    @AfterEach
    void backToOldOnly() throws SQLException {
        execute("UPDATE migration_settings SET setting_value = 'OLD_ONLY' WHERE setting_key = 'entitlement-write-strategy'");
    }

    @Test
    void anEmptyHistoryIsANoOpRunAndADualStrategyIsRefused() throws SQLException {
        execute("TRUNCATE refresh.order_history");
        assertThat(run()).isEqualTo(PipelineCommand.OK);

        execute("UPDATE migration_settings SET setting_value = 'DUAL_OLD_PRIMARY' WHERE setting_key = 'entitlement-write-strategy'");
        assertThat(run()).isEqualTo(PipelineCommand.REFUSED);
    }

    private static int run() {
        PostgreSQLContainer<?> pg = TestDatabase.postgres();
        return SpringApplication.exit(SpringApplication.run(RefreshPipelineApplication.class, "old-job",
                "--spring.datasource.url=" + pg.getJdbcUrl(), "--spring.datasource.username=" + pg.getUsername(),
                "--spring.datasource.password=" + pg.getPassword()));
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = TestDatabase.dataSource().getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
