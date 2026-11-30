package com.platform1.discount.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.platform1.discount.experiment.Experiment;
import com.platform1.discount.experiment.ExperimentCatalog;
import com.platform1.discount.experiment.Experiments;
import com.platform1.discount.experiment.ExposureLogger;
import com.platform1.discount.experiment.Variant;
import com.platform1.discount.support.TestcontainersConfig;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * The experiment end to end through the HTTP API and real PostgreSQL/Redis. User IDs are unique per test because the
 * shared context's ExposureLogger remembers (experiment, user) pairs across tests.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@AutoConfigureMockMvc
class ExperimentEvaluateIT {

    private static final String EXP = "first-order-pct";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ExperimentCatalog catalog;
    @Autowired ExposureLogger exposures;
    @Autowired io.micrometer.core.instrument.MeterRegistry metrics;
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

    private ResultActions evaluate(String user, String product) throws Exception {
        return mvc.perform(post("/v1/discounts/evaluate").contentType(MediaType.APPLICATION_JSON).content(
                "{\"userId\":\"" + user + "\",\"items\":[{\"productId\":\"" + product + "\",\"listPrice\":100.00}]}"));
    }

    /** The first synthetic user ID with this prefix that the running experiment puts in the given variant. */
    private String userIn(String variant, String prefix) {
        Experiment e = catalog.running().orElseThrow();
        return IntStream.range(0, 10_000).mapToObj(i -> prefix + "-" + i)
                .filter(u -> e.assign(u).map(Variant::name).filter(variant::equals).isPresent())
                .findFirst().orElseThrow();
    }

    private long exposureRows(String user) {
        exposures.flush();
        return jdbc.sql("SELECT count(*) FROM exposure_log WHERE user_id = :u").param("u", user)
                .query(Long.class).single();
    }

    @Test
    void treatmentUsersGetTheOverriddenDiscountAndTheResponseNamesTheVariant() throws Exception {
        experiments.insert(EXP, Experiments.FIRST_ORDER_25, 100, "RUNNING");
        String treated = userIn("treatment", "tr"), control = userIn("control", "ct");

        evaluate(treated, "p1").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].discountPercent").value(25.0))
                .andExpect(jsonPath("$.items[0].finalPrice").value(75.0))
                .andExpect(jsonPath("$.items[0].rule").value("first-order-default"))
                .andExpect(jsonPath("$.experiment.experimentId").value(EXP))
                .andExpect(jsonPath("$.experiment.variant").value("treatment"));
        long treatedBefore = guardrailCount("treatment"), controlBefore = guardrailCount("control");
        evaluate(control, "p1").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].discountPercent").value(20.0))
                .andExpect(jsonPath("$.experiment.variant").value("control"));
        evaluate(treated, "p1").andExpect(status().isOk());
        // Guardrails: latency and outcome per variant, so the arms can be compared on more than conversion.
        assertThat(guardrailCount("control")).isEqualTo(controlBefore + 1);
        assertThat(guardrailCount("treatment")).isEqualTo(treatedBefore + 1);
    }

    long guardrailCount(String variant) {
        var t = metrics.find("experiment.evaluate").tag("experiment", EXP).tag("variant", variant).tag("outcome", "ok").timer();
        return t == null ? 0 : t.count();
    }

    @Test
    void theOverrideOnlyTouchesItsRule() throws Exception {
        experiments.insert(EXP, Experiments.FIRST_ORDER_25, 100, "RUNNING");
        evaluate(userIn("treatment", "camp"), "promo-sku-1")
                .andExpect(jsonPath("$.items[0].rule").value("campaign-demo"))
                .andExpect(jsonPath("$.items[0].discountPercent").value(30.0));   // campaign still wins, unchanged
    }

    @Test
    void repeatViewsKeepTheVariantAndLogOneExposure() throws Exception {
        experiments.insert(EXP, Experiments.FIRST_ORDER_25, 100, "RUNNING");
        String user = userIn("treatment", "repeat");
        for (int i = 0; i < 5; i++) {
            evaluate(user, "p" + i).andExpect(jsonPath("$.experiment.variant").value("treatment"));
        }
        assertThat(exposureRows(user)).isEqualTo(1);
        String variant = jdbc.sql("SELECT variant FROM exposure_log WHERE user_id = :u").param("u", user)
                .query(String.class).single();
        assertThat(variant).isEqualTo("treatment");
    }

    @Test
    void usersOutsideTheTrafficSeeNoExperimentAndAreNotLogged() throws Exception {
        experiments.insert(EXP, Experiments.FIRST_ORDER_25, 0, "RUNNING");
        evaluate("outside-1", "p1").andExpect(status().isOk())
                .andExpect(jsonPath("$.experiment").doesNotExist())
                .andExpect(jsonPath("$.items[0].discountPercent").value(20.0));
        assertThat(exposureRows("outside-1")).isZero();
    }

    @Test
    void aStoppedExperimentIsNoLongerServed() throws Exception {
        experiments.insert(EXP, Experiments.FIRST_ORDER_25, 100, "RUNNING");
        String user = userIn("treatment", "stop");
        evaluate(user, "p1").andExpect(jsonPath("$.experiment.variant").value("treatment"));

        jdbc.sql("UPDATE experiments SET status = 'STOPPED' WHERE experiment_id = :id").param("id", EXP).update();
        catalog.invalidate();
        evaluate(user, "p1").andExpect(jsonPath("$.experiment").doesNotExist())
                .andExpect(jsonPath("$.items[0].discountPercent").value(20.0));
    }

    @Test
    void anInvalidExperimentFallsBackToNormalPricesInsteadOfErrors() throws Exception {
        experiments.insert(EXP, """
                [{"name":"control","weight":50},
                 {"name":"treatment","weight":50,"overrides":{"campaign-demo":{"percent":"35%"}}}]""", 100, "RUNNING");
        IntStream.range(0, 20).forEach(i -> {
            try {
                evaluate("bad-exp-" + i, "promo-sku-1").andExpect(status().isOk())
                        .andExpect(jsonPath("$.experiment").doesNotExist())
                        .andExpect(jsonPath("$.items[0].discountPercent").value(30.0));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }
}
