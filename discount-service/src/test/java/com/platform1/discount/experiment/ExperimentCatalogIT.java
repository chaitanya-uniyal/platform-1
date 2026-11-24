package com.platform1.discount.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.support.TestcontainersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfig.class)
class ExperimentCatalogIT {

    @Autowired JdbcClient jdbc;
    @Autowired ExperimentCatalog catalog;
    @Autowired ExposureLogger exposures;
    Experiments experiments;

    @BeforeEach
    void setUp() {
        experiments = new Experiments(jdbc, catalog, exposures);
        experiments.deleteAll();
    }

    @AfterEach
    void tearDown() {
        experiments.deleteAll();
    }

    @Test
    void loadsTheRunningExperimentFromJsonbAndValidatesItAgainstTheSeededRules() {
        experiments.insert("exp-draft", Experiments.FIRST_ORDER_25, 100, "DRAFT");
        assertThat(catalog.running()).isEmpty();

        experiments.insert("exp-run", Experiments.FIRST_ORDER_25, 40, "RUNNING");
        Experiment e = catalog.running().orElseThrow();
        assertThat(e.experimentId()).isEqualTo("exp-run");
        assertThat(e.trafficPct()).isEqualTo(40);
        assertThat(e.bucketsPerVariant()).containsEntry("control", 20).containsEntry("treatment", 20);
    }

    @Test
    void theDatabaseAllowsOnlyOneRunningExperiment() {
        experiments.insert("exp-a", Experiments.FIRST_ORDER_25, 100, "RUNNING");
        assertThatThrownBy(() -> experiments.insert("exp-b", Experiments.FIRST_ORDER_25, 100, "RUNNING"))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("experiments_one_running_idx");
        experiments.insert("exp-c", Experiments.FIRST_ORDER_25, 100, "STOPPED");   // others are unaffected
    }

    @Test
    void anInvalidRunningExperimentIsNotServed() {
        experiments.insert("exp-bad", """
                [{"name":"control","weight":50},
                 {"name":"t","weight":50,"overrides":{"campaign-demo":{"percent":"35%"}}}]""", 100, "RUNNING");
        assertThat(catalog.running()).isEmpty();
    }
}
