package com.platform1.discount.refresh.worker;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * The work command's sessions (I3a Phase 7): every connection it borrows carries
 * {@code idle_in_transaction_session_timeout = lease ttl}, so the server ends a session left idle inside a
 * transaction for longer than a lease.
 *
 * <p>Why: a worker frozen INSIDE its write batch (a GC pause, a hung or cut-off host) keeps its shard's row locked
 * (the lease renewal) and the write-strategy row locked (FOR SHARE). Its lease expires, but a claim skips locked rows,
 * so nobody can take the shard over and a strategy switch waits, for as long as the session lives: until TCP gives up,
 * 2 hours by default. Ending the session rolls the batch back and frees both rows within a lease. A dead process was
 * never the problem: its sockets close and PostgreSQL rolls back at once.
 *
 * <p>A healthy session is never idle that long: the streaming read waits inside its transaction while its worker
 * waits for the throttle (at most half a lease, which work enforces) and writes a batch.
 */
public final class SessionTimeoutDataSource extends DelegatingDataSource {

    private final String setSql;

    public SessionTimeoutDataSource(DataSource target, Duration idleInTransaction) {
        super(target);
        if (idleInTransaction.toMillis() < 1) {
            throw new IllegalArgumentException("the idle-in-transaction timeout must be >= 1 ms, was " + idleInTransaction);
        }
        this.setSql = "SET idle_in_transaction_session_timeout = " + idleInTransaction.toMillis();
    }

    @Override
    public Connection getConnection() throws SQLException {
        return withTimeout(super.getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return withTimeout(super.getConnection(username, password));
    }

    private Connection withTimeout(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(setSql);   // session level (the pool hands out autocommit connections); kept while pooled
            return c;
        } catch (SQLException | RuntimeException e) {
            c.close();
            throw e;
        }
    }
}
