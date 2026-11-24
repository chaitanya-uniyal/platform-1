package com.platform1.discount.experiment;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Raw rows only; parsing and validation live in {@link ExperimentCatalog}, so one bad row cannot fail the query. */
@Repository
public class ExperimentRepository {

    /** The {@code experiments} row as stored; {@code variantsJson} is the JSONB column as text. */
    public record Row(String experimentId, String name, String variantsJson, int trafficPct, String status) {}

    private final JdbcClient jdbc;

    public ExperimentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Row> findRunning() {
        return jdbc.sql("SELECT experiment_id, name, variants, traffic_pct, status FROM experiments "
                        + "WHERE status = 'RUNNING'")
                .query((rs, n) -> new Row(rs.getString("experiment_id"), rs.getString("name"),
                        rs.getString("variants"), rs.getInt("traffic_pct"), rs.getString("status")))
                .list();
    }
}
