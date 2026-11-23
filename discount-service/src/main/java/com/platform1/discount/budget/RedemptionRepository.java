package com.platform1.discount.budget;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class RedemptionRepository {

    private static final String COLUMNS = "redemption_id, idempotency_key, user_id, campaign_id, amount, created_at";

    private final JdbcClient jdbc;

    public RedemptionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Redemption> findByIdempotencyKey(String key) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM redemptions WHERE idempotency_key = :k")
                .param("k", key).query(RedemptionRepository::map).optional();
    }

    /** @throws org.springframework.dao.DuplicateKeyException if the idempotency key already exists (the safety net) */
    public Redemption insert(RedeemCommand cmd) {
        return jdbc.sql("INSERT INTO redemptions (idempotency_key, user_id, campaign_id, amount) "
                        + "VALUES (:k, :u, :c, :a) RETURNING " + COLUMNS)
                .param("k", cmd.idempotencyKey()).param("u", cmd.userId())
                .param("c", cmd.campaignId()).param("a", cmd.amount())
                .query(RedemptionRepository::map).single();
    }

    private static Redemption map(ResultSet rs, int row) throws SQLException {
        return new Redemption(
                rs.getObject("redemption_id", UUID.class),
                rs.getString("idempotency_key"),
                rs.getString("user_id"),
                rs.getString("campaign_id"),
                rs.getBigDecimal("amount"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
