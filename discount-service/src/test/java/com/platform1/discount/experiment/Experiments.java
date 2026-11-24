package com.platform1.discount.experiment;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Test helper: creates and removes SYNTHETIC experiments, and keeps the shared context's catalog in step. */
public final class Experiments {

    public static final String FIRST_ORDER_25 = """
            [{"name":"control","weight":50},
             {"name":"treatment","weight":50,"overrides":{"first-order-default":{"percent":25}}}]""";

    private final JdbcClient jdbc;
    private final ExperimentCatalog catalog;

    public Experiments(JdbcClient jdbc, ExperimentCatalog catalog) {
        this.jdbc = jdbc;
        this.catalog = catalog;
    }

    public void insert(String id, String variantsJson, int trafficPct, String status) {
        jdbc.sql("INSERT INTO experiments (experiment_id, name, variants, traffic_pct, status) "
                        + "VALUES (:id, :name, CAST(:v AS jsonb), :t, :s)")
                .param("id", id).param("name", "synthetic " + id).param("v", variantsJson)
                .param("t", trafficPct).param("s", status).update();
        catalog.invalidate();
    }

    /** Exposures first: exposure_log has a foreign key to experiments. */
    public void deleteAll() {
        jdbc.sql("DELETE FROM exposure_log").update();
        jdbc.sql("DELETE FROM experiments").update();
        catalog.invalidate();
    }
}
