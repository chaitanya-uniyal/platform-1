package com.platform1.discount.entitlement;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** PostgreSQL entitlement store: the source of truth behind the cache. */
@Repository
public class EntitlementRepository implements EntitlementReader {

    // The WHERE on the conflict branch makes "apply only if newer" atomic in the database. Two
    // consumers racing on the same user cannot move the version backwards, which a read-then-write in
    // Java could not guarantee.
    private static final String UPSERT_IF_NEWER = """
            INSERT INTO entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at)
            VALUES (:userId, :eligible, :tier, :version, :updatedAt)
            ON CONFLICT (user_id) DO UPDATE
               SET first_order_eligible = EXCLUDED.first_order_eligible,
                   repeat_tier          = EXCLUDED.repeat_tier,
                   version              = EXCLUDED.version,
                   updated_at           = EXCLUDED.updated_at
             WHERE entitlements.version < EXCLUDED.version
            """;

    private final JdbcClient jdbc;

    public EntitlementRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Entitlement> find(String userId) {
        return jdbc.sql("SELECT user_id, first_order_eligible, repeat_tier, version, updated_at "
                        + "FROM entitlements WHERE user_id = :userId")
                .param("userId", userId)
                .query(EntitlementRepository::map)
                .optional();
    }

    /** @return true if the row was inserted or advanced; false if the stored version was already >= this one. */
    public boolean upsertIfNewer(Entitlement e) {
        return jdbc.sql(UPSERT_IF_NEWER)
                        .param("userId", e.userId())
                        .param("eligible", e.firstOrderEligible())
                        .param("tier", e.repeatTier().name())
                        .param("version", e.version())
                        .param("updatedAt", OffsetDateTime.ofInstant(e.updatedAt(), ZoneOffset.UTC))
                        .update()
                == 1;
    }

    private static Entitlement map(ResultSet rs, int row) throws SQLException {
        return new Entitlement(
                rs.getString("user_id"),
                rs.getBoolean("first_order_eligible"),
                RepeatTier.valueOf(rs.getString("repeat_tier")),
                rs.getLong("version"),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
