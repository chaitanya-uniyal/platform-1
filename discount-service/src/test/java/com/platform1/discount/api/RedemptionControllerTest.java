package com.platform1.discount.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.platform1.discount.support.TestcontainersConfig;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class RedemptionControllerTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    private String campaign(String budget) {
        String id = "c-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO campaigns VALUES (:id, :b::numeric, :b::numeric, 5.00, 'ACTIVE')")
                .param("id", id).param("b", budget).update();
        return id;
    }

    private ResultActions redeem(String key, String campaign, String amount) throws Exception {
        var req = post("/v1/redemptions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"u1\",\"campaignId\":\"" + campaign + "\",\"amount\":" + amount + "}");
        if (key != null) {
            req.header("Idempotency-Key", key);
        }
        return mvc.perform(req);
    }

    private static String key() {
        return "k-" + UUID.randomUUID();
    }

    @Test
    void firstCallCreatesAndARetryReplays() throws Exception {
        String c = campaign("10.00"), k = key();
        redeem(k, c, "2.00").andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.redemptionId").exists())
                .andExpect(jsonPath("$.amount").value(2.0));
        redeem(k, c, "2.00").andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"));
    }

    @Test
    void reusedKeyWithDifferentBodyIs409() throws Exception {
        String c = campaign("10.00"), k = key();
        redeem(k, c, "2.00").andExpect(status().isCreated());
        redeem(k, c, "3.00").andExpect(status().isConflict())
                .andExpect(header().string("Content-Type", "application/problem+json"));
    }

    @Test
    void exhaustedBudgetIs422WithAReason() throws Exception {
        redeem(key(), campaign("1.00"), "2.00").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.reason").value("INSUFFICIENT_BUDGET"));
    }

    @Test
    void unknownCampaignIs404() throws Exception {
        redeem(key(), "does-not-exist", "1.00").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.reason").value("CAMPAIGN_NOT_FOUND"));
    }

    @Test
    void missingOrMalformedKeyAndBadAmountsAre400() throws Exception {
        String c = campaign("10.00");
        redeem(null, c, "1.00").andExpect(status().isBadRequest());
        redeem("short", c, "1.00").andExpect(status().isBadRequest());
        redeem("bad key with spaces!", c, "1.00").andExpect(status().isBadRequest());
        redeem(key(), c, "0.00").andExpect(status().isBadRequest());
        redeem(key(), c, "1.005").andExpect(status().isBadRequest());
    }

    /** Review finding: with a constrained header, body errors arrive as HandlerMethodValidationException; keep the list. */
    @Test
    void bodyValidationErrorsListTheFieldEvenWithAConstrainedHeader() throws Exception {
        redeem(key(), campaign("10.00"), "0.00").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("amount"));
        redeem("bad key!", campaign("10.00"), "1.00").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"));
    }

    /** Review finding: U+0000 passed @NotBlank and made PostgreSQL fail with a 500. */
    @Test
    void controlCharactersInIdsAre400NotA500() throws Exception {
        mvc.perform(post("/v1/redemptions").header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"u\\u0000x\",\"campaignId\":\"c1\",\"amount\":1.00}"))
                .andExpect(status().isBadRequest());
    }
}
