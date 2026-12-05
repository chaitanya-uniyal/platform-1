package com.platform1.discount.refresh.plan;

import com.platform1.discount.refresh.calibrate.LeastSquares;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import javax.sql.DataSource;

/** refresh.cost_models: saves a calibration, loads the latest one. */
public final class CostModelStore {

    private final DataSource dataSource;

    public CostModelStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** @return the stored model (with its id) */
    public CostModel save(LeastSquares.Fit fit, int ranges, long users, long orders) {
        try (Connection c = dataSource.getConnection(); PreparedStatement s = c.prepareStatement(
                "INSERT INTO refresh.cost_models (per_range_us, per_user_us, per_order_us, r_squared, sample_ranges, "
                        + "sample_users, sample_orders) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING model_id")) {
            s.setDouble(1, fit.b0());
            s.setDouble(2, fit.b1());
            s.setDouble(3, fit.b2());
            s.setDouble(4, fit.rSquared());
            s.setInt(5, ranges);
            s.setLong(6, users);
            s.setLong(7, orders);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return new CostModel(rs.getLong(1), fit.b0(), fit.b1(), fit.b2());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("saving the cost model failed: " + e.getMessage(), e);
        }
    }

    public Optional<CostModel> latest() {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT model_id, per_range_us, per_user_us, per_order_us "
                     + "FROM refresh.cost_models ORDER BY model_id DESC LIMIT 1")) {
            return rs.next()
                    ? Optional.of(new CostModel(rs.getLong(1), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4)))
                    : Optional.empty();
        } catch (SQLException e) {
            throw new IllegalStateException("loading the cost model failed: " + e.getMessage(), e);
        }
    }
}
