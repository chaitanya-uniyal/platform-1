package com.platform1.discount.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.support.TestcontainersConfig;
import com.platform1.discount.entitlement.RepeatTier;
import java.time.Instant;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@org.springframework.context.annotation.Import(TestcontainersConfig.class)
@AutoConfigureMockMvc
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
class DiscountControllerTest {

    @Autowired MockMvc mvc;
    @Autowired EntitlementRepository store;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient jdbc;
    @Autowired com.platform1.discount.rollout.FeatureFlags featureFlags;
    @Autowired com.platform1.discount.legacy.SimulatedOrderService orderService;

    private static String body(String userId, String items) {
        return "{\"userId\":\"" + userId + "\",\"items\":" + items + "}";
    }

    private org.springframework.test.web.servlet.ResultActions evaluate(String json) throws Exception {
        return mvc.perform(post("/v1/discounts/evaluate").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    @Test
    void unknownUserIsTreatedAsNewAndGetsFirstOrderDiscount() throws Exception {
        evaluate(body("brand-new", "[{\"productId\":\"p1\",\"listPrice\":100.00}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].rule").value("first-order-default"))
                .andExpect(jsonPath("$.items[0].discountPercent").value(20.0))
                .andExpect(jsonPath("$.items[0].finalPrice").value(80.0))
                .andExpect(jsonPath("$.experiment").doesNotExist());
    }

    @Test
    void returningUserGetsTierDiscount() throws Exception {
        store.upsertIfNewer(new Entitlement("gold-user", false, RepeatTier.GOLD, 12, Instant.now()));
        evaluate(body("gold-user", "[{\"productId\":\"p1\",\"listPrice\":200.00}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].rule").value("repeat-tier-default"))
                .andExpect(jsonPath("$.items[0].finalPrice").value(170.0));
    }

    @Test
    void campaignProductOverridesFirstOrder() throws Exception {
        evaluate(body("brand-new", "[{\"productId\":\"promo-sku-1\",\"listPrice\":100.00}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].rule").value("campaign-demo"))
                .andExpect(jsonPath("$.items[0].finalPrice").value(70.0));
    }

    @Test
    void returnsCorrelationIdHeader() throws Exception {
        evaluate(body("u", "[{\"productId\":\"p\",\"listPrice\":1.00}]"))
                .andExpect(header().exists("X-Correlation-Id"));
        mvc.perform(post("/v1/discounts/evaluate").header("X-Correlation-Id", "abc-123")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("u", "[{\"productId\":\"p\",\"listPrice\":1.00}]")))
                .andExpect(header().string("X-Correlation-Id", "abc-123"));
    }

    @Test
    void unsafeCorrelationIdIsReplaced() throws Exception {
        mvc.perform(post("/v1/discounts/evaluate").header("X-Correlation-Id", "bad id with spaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("u", "[{\"productId\":\"p\",\"listPrice\":1.00}]")))
                .andExpect(header().string("X-Correlation-Id", org.hamcrest.Matchers.not("bad id with spaces")));
    }

    @Test
    void rejectsEmptyItemList() throws Exception {
        evaluate(body("u", "[]"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Content-Type", "application/problem+json"))
                .andExpect(jsonPath("$.errors[0].field").value("items"));
    }

    @Test
    void rejectsTooManyItems() throws Exception {
        String items = IntStream.rangeClosed(1, EvaluateRequest.MAX_ITEMS + 1)
                .mapToObj(i -> "{\"productId\":\"p" + i + "\",\"listPrice\":1.00}")
                .collect(Collectors.joining(",", "[", "]"));
        evaluate(body("u", items)).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsNegativePriceAndNamesTheField() throws Exception {
        evaluate(body("u", "[{\"productId\":\"p\",\"listPrice\":-1.00}]"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("items[0].listPrice"));
    }

    @Test
    void rejectsSubCentPrecision() throws Exception {
        evaluate(body("u", "[{\"productId\":\"p\",\"listPrice\":1.005}]")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsBlankUserAndMissingPrice() throws Exception {
        evaluate(body(" ", "[{\"productId\":\"p\"}]")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsMalformedJson() throws Exception {
        evaluate("{not json").andExpect(status().isBadRequest());
    }

    @Test
    void probesAndMetricsAreExposed() throws Exception {
        evaluate(body("u", "[{\"productId\":\"p\",\"listPrice\":1.00}]")).andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/actuator/health/readiness"))
                .andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(org.hamcrest.Matchers.containsString("discount_evaluate_seconds_bucket")))
                // Registered at start, so the series exists at 0 before any shadow traffic (never incremented: an
                // invariant), and Prometheus increase() can count the first real mismatch of every series.
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(org.hamcrest.Matchers.containsString(
                                "discount_shadow_mismatch_total{cause=\"unexpected\",reason=\"price\"} 0.0")));
    }

    @Test
    void shadowMismatchesAreExportedUnderThePlansMetricName() throws Exception {
        var flags = new com.platform1.discount.rollout.Flags(jdbc, featureFlags);
        orderService.put("dc-shadow", java.util.List.of(new com.platform1.discount.legacy.OrderHistory.Order(
                "o1", com.platform1.discount.entitlement.OrderStatus.CANCELLED, true)));
        flags.set(com.platform1.discount.rollout.Flag.PRECOMPUTED_READ_PATH, 0, true);
        try {
            evaluate(body("dc-shadow", "[{\"productId\":\"p\",\"listPrice\":1.00}]")).andExpect(status().isOk());
            String series = "discount_shadow_mismatch_total{cause=\"definition\",reason=\"first_order\"}";
            String scrape = "";
            for (int i = 0; i < 100 && (!scrape.contains(series) || scrape.contains(series + " 0.0")); i++) {
                Thread.sleep(50);
                scrape = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/actuator/prometheus")).andReturn().getResponse().getContentAsString();
            }
            org.assertj.core.api.Assertions.assertThat(scrape)
                    .contains(series).doesNotContain(series + " 0.0")
                    .contains("discount_evaluate_seconds_count{path=\"legacy\"}");
        } finally {
            flags.reset();
        }
    }
}
