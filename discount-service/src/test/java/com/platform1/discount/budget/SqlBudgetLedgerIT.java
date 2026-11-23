package com.platform1.discount.budget;

import java.math.BigDecimal;
import org.springframework.beans.factory.annotation.Autowired;

class SqlBudgetLedgerIT extends BudgetLedgerContract {

    @Autowired SqlBudgetLedger sql;

    @Override
    BudgetLedger ledger() {
        return sql;
    }

    @Override
    BigDecimal spentBy(String user, String campaign) {
        return jdbc.sql("SELECT COALESCE((SELECT spent FROM user_campaign_spend WHERE user_id=:u AND campaign_id=:c), 0)")
                .param("u", user).param("c", campaign).query(BigDecimal.class).single();
    }
}
