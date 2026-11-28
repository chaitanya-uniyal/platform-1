package com.platform1.discount.rules;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Loads all rule definitions (disabled and out-of-window ones included; the engine filters by time). */
@Repository
public class JdbcRuleCatalog implements RuleCatalog {

    private static final TypeReference<Map<String, Object>> PARAMS = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public JdbcRuleCatalog(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public List<DiscountRuleDefinition> allRules() {
        return jdbc.sql("SELECT rule_id, type, params, priority, active_from, active_to, enabled FROM discount_rules ORDER BY rule_id")
                .query(this::map)
                .list();
    }

    private DiscountRuleDefinition map(ResultSet rs, int row) throws SQLException {
        try {
            OffsetDateTime from = rs.getObject("active_from", OffsetDateTime.class);
            OffsetDateTime to = rs.getObject("active_to", OffsetDateTime.class);
            return new DiscountRuleDefinition(
                    rs.getString("rule_id"),
                    RuleType.valueOf(rs.getString("type")),
                    json.readValue(rs.getString("params"), PARAMS),
                    rs.getInt("priority"),
                    from == null ? null : from.toInstant(),
                    to == null ? null : to.toInstant(),
                    rs.getBoolean("enabled"));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("rule " + rs.getString("rule_id") + " has malformed params", e);
        }
    }
}
