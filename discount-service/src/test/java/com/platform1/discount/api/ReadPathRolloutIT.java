package com.platform1.discount.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.OrderStatus;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.legacy.OrderHistory;
import com.platform1.discount.legacy.SimulatedOrderService;
import com.platform1.discount.rollout.FeatureFlags;
import com.platform1.discount.rollout.Flag;
import com.platform1.discount.rollout.Flags;
import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.DoubleSupplier;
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

/** Rollout of the precomputed read path through the HTTP API, with the SIMULATED order service as the legacy path. */
@SpringBootTest
@Import(TestcontainersConfig.class)
@AutoConfigureMockMvc
class ReadPathRolloutIT {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired FeatureFlags featureFlags;
    @Autowired SimulatedOrderService orderService;
    @Autowired EntitlementRepository entitlements;
    @Autowired MeterRegistry metrics;
    Flags flags;

    @BeforeEach
    void setUp() {
        flags = new Flags(jdbc, featureFlags);
        orderService.setLatency(Duration.ofMillis(2), Duration.ZERO);
    }

    @AfterEach
    void tearDown() {
        flags.reset();
        orderService.setLatency(Duration.ofMillis(2), Duration.ZERO);
        orderService.setFailureRate(0);
    }

    private ResultActions evaluate(String user) throws Exception {
        return mvc.perform(post("/v1/discounts/evaluate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"" + user + "\",\"items\":[{\"productId\":\"p1\",\"listPrice\":100.00}]}"));
    }

    /** Sum over every series matching the tags (the mismatch counter has a reason and a cause tag). */
    private double count(String name, String... tags) {
        return metrics.find(name).tags(tags).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    private static void await(DoubleSupplier value, double atLeast) throws InterruptedException {
        await(value, atLeast, Duration.ofSeconds(5));
    }

    private static void await(DoubleSupplier value, double atLeast, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (value.getAsDouble() < atLeast && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(value.getAsDouble()).isGreaterThanOrEqualTo(atLeast);
    }

    /** A user whose only order was cancelled: ADR 0001 says first-time buyer, the legacy definition says not. */
    private String cancelledOnlyUser(String id) {
        orderService.put(id, List.of(new OrderHistory.Order("o-" + id, OrderStatus.CANCELLED, true)));
        return id;
    }

    @Test
    void atFullRolloutTheOrderServiceIsNeverCalled() throws Exception {
        long before = orderService.calls();
        evaluate(cancelledOnlyUser("rp-full")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].discountPercent").value(20.0));
        assertThat(orderService.calls()).isEqualTo(before);
    }

    @Test
    void atZeroPercentTheLegacyPathServesItsOwnDefinition() throws Exception {
        flags.set(Flag.PRECOMPUTED_READ_PATH, 0, false);
        long before = orderService.calls();
        evaluate(cancelledOnlyUser("rp-legacy")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].rule").value("repeat-tier-default"))
                .andExpect(jsonPath("$.items[0].discountPercent").value(5.0));   // the cancelled order counted
        assertThat(orderService.calls()).isEqualTo(before + 1);
    }

    @Test
    void shadowServesLegacyAndCountsTheDisagreement() throws Exception {
        flags.set(Flag.PRECOMPUTED_READ_PATH, 0, true);
        double before = count("discount.shadow.mismatch", "reason", "first_order", "cause", "definition");
        double unexpected = count("discount.shadow.mismatch", "cause", "unexpected");
        double comparisons = count("discount.shadow.comparisons");
        evaluate(cancelledOnlyUser("rp-shadow")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].discountPercent").value(5.0));   // the user still gets legacy
        await(() -> count("discount.shadow.comparisons"), comparisons + 1);
        // Expected: ADR 0001 (a cancelled order does not count) explains the disagreement.
        assertThat(count("discount.shadow.mismatch", "reason", "first_order", "cause", "definition"))
                .isEqualTo(before + 1);
        assertThat(count("discount.shadow.mismatch", "cause", "unexpected")).isEqualTo(unexpected);
    }

    @Test
    void aDisagreementTheDefinitionDoesNotExplainIsUnexpected() throws Exception {
        flags.set(Flag.PRECOMPUTED_READ_PATH, 0, true);
        // A PLACED, linked order that never reached the precomputed store (a lost or lagging event).
        orderService.put("rp-lost", List.of(new OrderHistory.Order("o1", OrderStatus.PLACED, true)));
        double before = count("discount.shadow.mismatch", "reason", "first_order", "cause", "unexpected");
        double comparisons = count("discount.shadow.comparisons");
        evaluate("rp-lost").andExpect(status().isOk());
        await(() -> count("discount.shadow.comparisons"), comparisons + 1);
        // Decided at the recheck (rollout.shadow-recheck-delay, 10 s): the event never arrives, so not lag.
        await(() -> count("discount.shadow.mismatch", "reason", "first_order", "cause", "unexpected"), before + 1,
                Duration.ofSeconds(20));
        assertThat(count("discount.shadow.mismatch", "reason", "first_order", "cause", "unexpected"))
                .isEqualTo(before + 1);
        assertThat(count("discount.shadow.mismatch", "reason", "first_order", "cause", "lag")).isZero();
    }

    @Test
    void shadowCountsNoMismatchWhenBothPathsAgree() throws Exception {
        flags.set(Flag.PRECOMPUTED_READ_PATH, 0, true);
        String user = "rp-agree";
        orderService.put(user, List.of(new OrderHistory.Order("o1", OrderStatus.PLACED, true)));
        entitlements.upsertIfNewer(new Entitlement(user, false, RepeatTier.BRONZE, 1, Instant.now()));
        double comparisons = count("discount.shadow.comparisons");
        double mismatches = count("discount.shadow.mismatch");
        evaluate(user).andExpect(jsonPath("$.items[0].discountPercent").value(5.0));
        // Comparisons are counted after their mismatch, so this await is a true completion signal.
        await(() -> count("discount.shadow.comparisons"), comparisons + 1);
        assertThat(count("discount.shadow.mismatch")).isEqualTo(mismatches);
    }

    @Test
    void aSlowOrderServiceIsA503ForLegacyUsersOnly() throws Exception {
        flags.set(Flag.PRECOMPUTED_READ_PATH, 0, false);
        orderService.setLatency(Duration.ofSeconds(2), Duration.ZERO);   // beyond the 500 ms read timeout
        evaluate("rp-slow").andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Content-Type", "application/problem+json"));

        flags.set(Flag.PRECOMPUTED_READ_PATH, 100, false);   // the precomputed path does not depend on it
        evaluate("rp-slow").andExpect(status().isOk());
    }

    @Test
    void theCorrelationIdReachesTheOrderServiceAndTheCallIsAnHttpClientMetric() throws Exception {
        flags.set(Flag.PRECOMPUTED_READ_PATH, 0, false);
        mvc.perform(post("/v1/discounts/evaluate").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Correlation-Id", "rp-corr-1")
                        .content("{\"userId\":\"rp-corr\",\"items\":[{\"productId\":\"p1\",\"listPrice\":1.00}]}"))
                .andExpect(status().isOk());
        assertThat(orderService.lastCorrelationId()).isEqualTo("rp-corr-1");
        assertThat(metrics.find("http.client.requests").timers()).isNotEmpty();
    }

    @Test
    void theKillSwitchMovesTrafficBackWithoutARedeploy() throws Exception {
        String user = cancelledOnlyUser("rp-kill");
        evaluate(user).andExpect(jsonPath("$.items[0].discountPercent").value(20.0));   // precomputed
        flags.set(Flag.PRECOMPUTED_READ_PATH, 0, false);
        evaluate(user).andExpect(jsonPath("$.items[0].discountPercent").value(5.0));    // legacy
        assertThat(metrics.find("discount.evaluate").tag("path", "legacy").timer().count()).isPositive();
    }
}
