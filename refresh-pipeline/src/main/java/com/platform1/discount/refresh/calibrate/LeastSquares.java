package com.platform1.discount.refresh.calibrate;

import java.util.List;

/**
 * Ordinary least squares for {@code y = b0 + b1 * x1 + b2 * x2}: the three normal equations
 * {@code (X^T X) b = X^T y}, solved by Gaussian elimination with partial pivoting. Small and exact enough for a
 * calibration with tens of samples; no library for a 3 x 3 system.
 */
public final class LeastSquares {

    /** One observation. */
    public record Point(double x1, double x2, double y) {
    }

    /** The fitted coefficients and R² (the share of the variance in y that the model explains; 1 = perfect). */
    public record Fit(double b0, double b1, double b2, double rSquared) {
    }

    private LeastSquares() {
    }

    /** @throws IllegalArgumentException with fewer than 3 points, or when the columns are linearly dependent */
    public static Fit fit(List<Point> points) {
        if (points.size() < 3) {
            throw new IllegalArgumentException("need at least 3 points, got " + points.size());
        }
        double[][] a = new double[3][4];   // augmented matrix [X^T X | X^T y]
        for (Point p : points) {
            double[] row = {1, p.x1(), p.x2()};
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    a[i][j] += row[i] * row[j];
                }
                a[i][3] += row[i] * p.y();
            }
        }
        double[] b = solve(a);
        double mean = points.stream().mapToDouble(Point::y).average().orElseThrow();
        double residual = 0;
        double total = 0;
        for (Point p : points) {
            double predicted = b[0] + b[1] * p.x1() + b[2] * p.x2();
            residual += (p.y() - predicted) * (p.y() - predicted);
            total += (p.y() - mean) * (p.y() - mean);
        }
        return new Fit(b[0], b[1], b[2], total == 0 ? 1 : 1 - residual / total);
    }

    private static double[] solve(double[][] a) {
        int n = 3;
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int r = col + 1; r < n; r++) {
                if (Math.abs(a[r][col]) > Math.abs(a[pivot][col])) {
                    pivot = r;
                }
            }
            double[] swap = a[col];
            a[col] = a[pivot];
            a[pivot] = swap;
            // Relative to the column's scale: user and order counts are large, so an absolute epsilon would mislead.
            double scale = 0;
            for (int r = 0; r < n; r++) {
                scale = Math.max(scale, Math.abs(a[r][col]));
            }
            if (Math.abs(a[col][col]) <= 1e-12 * Math.max(scale, 1)) {
                throw new IllegalArgumentException("the samples do not separate the coefficients (dependent columns)");
            }
            for (int r = col + 1; r < n; r++) {
                double f = a[r][col] / a[col][col];
                for (int c = col; c <= n; c++) {
                    a[r][c] -= f * a[col][c];
                }
            }
        }
        double[] x = new double[n];
        for (int r = n - 1; r >= 0; r--) {
            double s = a[r][n];
            for (int c = r + 1; c < n; c++) {
                s -= a[r][c] * x[c];
            }
            x[r] = s / a[r][r];
        }
        return x;
    }
}
