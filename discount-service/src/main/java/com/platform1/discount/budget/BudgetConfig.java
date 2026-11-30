package com.platform1.discount.budget;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
class BudgetConfig {

    /** Fails at startup on an unknown ledger name, rather than at the first redemption. */
    @Bean
    RedemptionService redemptionService(List<BudgetLedger> ledgers, BudgetProperties props,
                                        RedemptionRepository redemptions, PlatformTransactionManager txManager,
                                        MeterRegistry metrics) {
        BudgetLedger ledger = ledgers.stream().filter(l -> l.name().equals(props.ledger())).findFirst()
                .orElseThrow(() -> new IllegalStateException("budget.ledger=" + props.ledger() + " unknown; available: "
                        + ledgers.stream().map(BudgetLedger::name).collect(Collectors.joining(", "))));
        // Bounded: a Redis reservation counts as in flight for budget.inflight-ttl, which must outlast this transaction.
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setTimeout((int) Math.max(1, props.redemptionTimeout().toSeconds()));
        return new RedemptionService(ledger, redemptions, tx, metrics);
    }
}
