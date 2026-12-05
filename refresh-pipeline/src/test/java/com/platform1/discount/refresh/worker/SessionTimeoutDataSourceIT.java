package com.platform1.discount.refresh.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.platform1.discount.refresh.TestDatabase;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

class SessionTimeoutDataSourceIT {

    @Test
    void everyBorrowedSessionCarriesTheTimeout() throws SQLException {
        PostgreSQLContainer<?> pg = TestDatabase.postgres();
        SessionTimeoutDataSource ds = new SessionTimeoutDataSource(TestDatabase.dataSource(), Duration.ofMillis(10_500));
        try (Connection c = ds.getConnection()) {
            assertThat(timeout(c)).isEqualTo("10500ms");
        }
        try (Connection c = ds.getConnection(pg.getUsername(), pg.getPassword())) {
            assertThat(timeout(c)).isEqualTo("10500ms");
        }
    }

    @Test
    void aSessionWhoseTimeoutCannotBeSetIsClosedNotHandedOut() throws SQLException {
        DataSource target = mock(DataSource.class);
        Connection c = mock(Connection.class);
        when(target.getConnection()).thenReturn(c);
        when(c.createStatement()).thenThrow(new SQLException("connection reset"));

        assertThatThrownBy(() -> new SessionTimeoutDataSource(target, Duration.ofSeconds(10)).getConnection())
                .hasMessage("connection reset");
        verify(c).close();
    }

    @Test
    void aZeroTimeoutWouldTurnTheProtectionOffAndIsRefused() {
        assertThatThrownBy(() -> new SessionTimeoutDataSource(TestDatabase.dataSource(), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String timeout(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SHOW idle_in_transaction_session_timeout")) {
            rs.next();
            return rs.getString(1);
        }
    }
}
