package com.platform1.discount.budget;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
class BudgetConfig {

    /** Fails at startup on an unknown ledger name, rather than at the first redemption. */
    @Bean
    RedemptionService redemptionService(List<BudgetLedger> ledgers, BudgetProperties props,
                                        RedemptionRepository redemptions, TransactionTemplate tx,
                                        MeterRegistry metrics) {
        BudgetLedger ledger = ledgers.stream().filter(l -> l.name().equals(props.ledger())).findFirst()
                .orElseThrow(() -> new IllegalStateException("budget.ledger=" + props.ledger() + " unknown; available: "
                        + ledgers.stream().map(BudgetLedger::name).collect(Collectors.joining(", "))));
        return new RedemptionService(ledger, redemptions, tx, metrics);
    }
}
