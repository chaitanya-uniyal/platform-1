package com.platform1.discount.migration.scylla;

import com.datastax.oss.driver.api.core.CqlSession;
import com.platform1.discount.migration.ToolkitCommand;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.cassandra.CassandraProperties;
import org.springframework.stereotype.Component;

/** {@code scylla-migrate}: creates the keyspace and applies the pending CQL migrations. */
@Component
public class ScyllaMigrateCommand implements ToolkitCommand {

    // A provider, not a CqlSession: Spring Boot's session bean is lazy, so commands that never use ScyllaDB
    // (seed) never connect to it.
    private final ObjectProvider<CqlSession> session;
    private final ScyllaProperties properties;
    private final CassandraProperties cassandra;

    public ScyllaMigrateCommand(ObjectProvider<CqlSession> session, ScyllaProperties properties, CassandraProperties cassandra) {
        this.session = session;
        this.properties = properties;
        this.cassandra = cassandra;
    }

    @Override
    public String name() {
        return "scylla-migrate";
    }

    @Override
    public String description() {
        return "create the ScyllaDB keyspace and apply pending CQL migrations";
    }

    @Override
    public int run() {
        new CqlMigrator(session.getObject(), properties.keyspace(), properties.replicationFactor(), cassandra.getLocalDatacenter())
                .migrate(CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, properties.keyspace()));
        return OK;
    }
}
