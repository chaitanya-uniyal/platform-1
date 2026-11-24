package com.platform1.discount.experiment;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Test helper: creates and removes SYNTHETIC experiments, and keeps the shared context's catalog in step. */
public final class Experiments {

    public static final String FIRST_ORDER_25 = """
            [{"name":"control","weight":50},
             {"name":"treatment","weight":50,"overrides":{"first-order-default":{"percent":25}}}]""";

    private final JdbcClient jdbc;
    private final ExperimentCatalog catalog;
    private final ExposureLogger exposures;

    public Experiments(JdbcClient jdbc, ExperimentCatalog catalog, ExposureLogger exposures) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.exposures = exposures;
    }

    public void insert(String id, String variantsJson, int trafficPct, String status) {
        jdbc.sql("INSERT INTO experiments (experiment_id, name, variants, traffic_pct, status) "
                        + "VALUES (:id, :name, CAST(:v AS jsonb), :t, :s)")
                .param("id", id).param("name", "synthetic " + id).param("v", variantsJson)
                .param("t", trafficPct).param("s", status).update();
        catalog.invalidate();
    }

    /**
     * Flush the shared context's writer first, then remove both tables in ONE statement. Two separate DELETEs raced the
     * background writer: an exposure committed between them broke the foreign key (review finding C3). A row still
     * queued after this is refused by the foreign key and given up by the logger, which does not affect the test.
     */
    public void deleteAll() {
        exposures.flush();
        jdbc.sql("TRUNCATE exposure_log, experiments").update();
        catalog.invalidate();
    }
}
