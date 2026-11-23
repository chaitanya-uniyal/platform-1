package com.platform1.discount.budget;

import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Test helper: creates SYNTHETIC campaigns and reads their state. */
final class Campaigns {

    private final JdbcClient jdbc;

    Campaigns(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    String create(String budget, String perUserCap) {
        String id = "c-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO campaigns VALUES (:id, :b::numeric, :b::numeric, :cap::numeric, 'ACTIVE')")
                .param("id", id).param("b", budget).param("cap", perUserCap).update();
        return id;
    }

    BigDecimal remaining(String id) {
        return jdbc.sql("SELECT budget_remaining FROM campaigns WHERE campaign_id = :id").param("id", id)
                .query(BigDecimal.class).single();
    }

    void setStatus(String id, String status) {
        jdbc.sql("UPDATE campaigns SET status = :s WHERE campaign_id = :id").param("s", status).param("id", id).update();
    }
}
