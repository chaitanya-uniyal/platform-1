package com.platform1.discount.entitlement;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Registry of users the platform knows about (ADR 0006). */
@Repository
public class KnownUsers {

    private final JdbcClient jdbc;

    public KnownUsers(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean exists(String userId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM known_users WHERE user_id = :u)")
                .param("u", userId)
                .query(Boolean.class)
                .single();
    }

    /** Idempotent. */
    public void register(String userId) {
        jdbc.sql("INSERT INTO known_users (user_id) VALUES (:u) ON CONFLICT DO NOTHING").param("u", userId).update();
    }
}
