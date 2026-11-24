package com.platform1.discount.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.experiment.ExperimentRepository;
import com.platform1.discount.rules.JdbcRuleCatalog;
import com.platform1.discount.support.TestcontainersConfig;
import java.math.BigDecimal;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * The "no N+1" guarantee: the I/O of one evaluate call must not grow with the number of items.
 * A 40-item request must cost at most one entitlement lookup (zero when cached) and zero rule queries.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class EvaluateIoBudgetIT {

    @Autowired EvaluationService service;
    @MockitoSpyBean EntitlementRepository entitlementRepo;
    @MockitoSpyBean JdbcRuleCatalog ruleDb;
    @MockitoSpyBean ExperimentRepository experimentDb;

    private EvaluateRequest request(String user, int items) {
        return new EvaluateRequest(user, IntStream.range(0, items)
                .mapToObj(i -> new EvaluateRequest.Item("p" + i, new BigDecimal("10.00"))).toList());
    }

    @Test
    void fortyItemsCostOneEntitlementLookupAndNoRuleQueriesOnceWarm() {
        service.evaluate(request("io-user", 1));   // warm: loads rules, caches the (absent) user
        clearInvocations(entitlementRepo, ruleDb, experimentDb);

        assertThat(service.evaluate(request("io-user", 40)).items()).hasSize(40);

        verify(entitlementRepo, never()).find("io-user");     // served from Redis (negative cache)
        verify(ruleDb, never()).allRules();                   // served from the JVM cache
        verify(experimentDb, never()).findRunning();          // experiment definition: JVM cache too
    }

    @Test
    void coldRequestStillCostsAtMostOneDatabaseLookupRegardlessOfItemCount() {
        clearInvocations(entitlementRepo);
        service.evaluate(request("cold-user", 40));
        verify(entitlementRepo, atMost(1)).find("cold-user");
    }
}
