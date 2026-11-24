package com.platform1.discount.rollout;

import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class FeatureFlagRepository {

    private final JdbcClient jdbc;

    public FeatureFlagRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** All flags in one query: there are a handful, and they are read together. */
    public Map<String, FlagState> findAll() {
        Map<String, FlagState> flags = new HashMap<>();
        jdbc.sql("SELECT flag_key, rollout_pct, shadow FROM feature_flags")
                .query(rs -> {
                    flags.put(rs.getString("flag_key"), new FlagState(rs.getInt("rollout_pct"), rs.getBoolean("shadow")));
                });
        return Map.copyOf(flags);
    }
}
