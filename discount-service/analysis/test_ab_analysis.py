"""Tests for ab_analysis.py. Run: python3 -m unittest discover -s discount-service/analysis -v

The chi-square tail is checked against exact closed forms (they exist for every integer df), so the numerical code is
verified independently of itself. The z-test is checked by calibration: on simulated A/A tests (no real difference)
it must flag about alpha of them, and on simulated A/B tests it must reach the textbook power. All data is SYNTHETIC.
"""
import contextlib
import csv
import io
import math
import os
import random
import tempfile
import unittest
from contextlib import redirect_stdout
from statistics import NormalDist

import ab_analysis as ab


def chi2_sf_closed_form(x, df):
    """Exact survival function for integer df (Abramowitz & Stegun 26.4.4 / 26.4.5)."""
    if df % 2 == 0:
        half = x / 2
        return math.exp(-half) * sum(half ** k / math.factorial(k) for k in range(df // 2))
    total = math.erfc(math.sqrt(x / 2))
    term_sum, denom = 0.0, 1.0
    for k in range(1, (df - 1) // 2 + 1):
        denom *= 2 * k - 1
        term_sum += x ** ((2 * k - 1) / 2) / denom
    return total + math.sqrt(2 / math.pi) * math.exp(-x / 2) * term_sum


class Chi2Tail(unittest.TestCase):

    def test_matches_the_exact_closed_forms(self):
        for df in (1, 2, 3, 4, 5, 10, 20, 49, 98, 99):
            for x in (0.01, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 100.0, 150.0):
                with self.subTest(df=df, x=x):
                    exact = chi2_sf_closed_form(x, df)
                    self.assertAlmostEqual(ab.chi2_sf(x, df), exact, delta=1e-12 + 1e-9 * exact)

    def test_textbook_critical_values(self):
        self.assertAlmostEqual(ab.chi2_sf(3.841458820694124, 1), 0.05, places=12)
        self.assertAlmostEqual(ab.chi2_sf(10.827566170662733, 1), 0.001, places=12)
        self.assertAlmostEqual(ab.chi2_sf(5.991464547107979, 2), 0.05, places=12)

    def test_edges(self):
        self.assertEqual(ab.chi2_sf(0.0, 3), 1.0)
        with self.assertRaises(ValueError):
            ab.chi2_sf(1.0, 0)


class ZTest(unittest.TestCase):

    def test_known_example(self):
        r = ab.two_proportion_z_test(100, 1000, 130, 1000)
        pooled = 230 / 2000
        z = 0.03 / math.sqrt(pooled * (1 - pooled) * (2 / 1000))
        self.assertAlmostEqual(r["z"], z, places=12)
        self.assertAlmostEqual(r["z"], 2.1027, places=4)
        self.assertAlmostEqual(r["p_value"], math.erfc(z / math.sqrt(2)), places=12)
        self.assertAlmostEqual(r["p_value"], 0.0355, places=4)
        se = math.sqrt(0.1 * 0.9 / 1000 + 0.13 * 0.87 / 1000)
        self.assertAlmostEqual(r["ci_low"], 0.03 - NormalDist().inv_cdf(0.975) * se, places=12)
        self.assertTrue(r["significant"])
        self.assertAlmostEqual(r["relative_lift"], 0.3, places=12)

    def test_identical_rates_and_degenerate_groups(self):
        self.assertEqual(ab.two_proportion_z_test(50, 500, 50, 500)["z"], 0.0)
        self.assertEqual(ab.two_proportion_z_test(0, 500, 0, 500)["p_value"], 1.0)
        with self.assertRaises(ValueError):
            ab.two_proportion_z_test(0, 0, 1, 10)

    def test_aa_false_positive_rate_is_about_alpha(self):
        rng = random.Random(20261124)
        runs, n, p, flagged = 2000, 2000, 0.10, 0
        for _ in range(runs):
            a = sum(rng.random() < p for _ in range(n))
            b = sum(rng.random() < p for _ in range(n))
            flagged += ab.two_proportion_z_test(a, n, b, n)["significant"]
        rate = flagged / runs
        print(f"\nA/A calibration: {flagged}/{runs} = {rate:.4f} flagged at alpha=0.05 (n={n}/arm, p={p})")
        self.assertGreater(rate, 0.035)
        self.assertLess(rate, 0.065)   # +-3 standard errors around 0.05 for 2000 runs

    def test_power_matches_the_normal_approximation(self):
        rng = random.Random(7)
        runs, n, p_a, p_b, hits = 400, 10_000, 0.100, 0.115, 0
        for _ in range(runs):
            a = sum(rng.random() < p_a for _ in range(n))
            b = sum(rng.random() < p_b for _ in range(n))
            hits += ab.two_proportion_z_test(a, n, b, n)["significant"]
        se = math.sqrt(p_a * (1 - p_a) / n + p_b * (1 - p_b) / n)
        theory = NormalDist().cdf((p_b - p_a) / se - NormalDist().inv_cdf(0.975))
        print(f"\nPower: {hits}/{runs} = {hits / runs:.3f} simulated vs {theory:.3f} theory (n={n}/arm, {p_a} vs {p_b})")
        self.assertAlmostEqual(hits / runs, theory, delta=0.05)


class Srm(unittest.TestCase):

    def test_exact_split_passes_and_a_four_point_skew_fails(self):
        self.assertAlmostEqual(ab.srm_test({"c": 5000, "t": 5000}, {"c": 50, "t": 50})["p_value"], 1.0)
        r = ab.srm_test({"c": 5200, "t": 4800}, {"c": 50, "t": 50})
        self.assertAlmostEqual(r["chi2"], 16.0, places=12)
        self.assertAlmostEqual(r["p_value"], math.erfc(math.sqrt(8)), places=15)
        self.assertLess(r["p_value"], 0.001)

    def test_uses_the_effective_split_not_the_nominal_weights(self):
        # What 34/33/33 at 50% traffic really allocates. At 49,000 users the wrong (nominal) expectation gives
        # p=0.0052, short of the 0.001 alarm; the error grows with the sample, so at 490,000 it is a false alarm.
        observed = {"a": 170_000, "b": 160_000, "c": 160_000}
        self.assertGreater(ab.srm_test(observed, {"a": 17, "b": 16, "c": 16})["p_value"], 0.5)
        self.assertLess(ab.srm_test(observed, {"a": 34, "b": 33, "c": 33})["p_value"], 0.001)

    def test_false_alarm_rate_under_a_correct_split(self):
        rng = random.Random(99)
        runs, n, alarms = 2000, 4000, 0
        for _ in range(runs):
            c = sum(rng.random() < 0.5 for _ in range(n))
            alarms += ab.srm_test({"c": c, "t": n - c}, {"c": 50, "t": 50})["p_value"] < 0.001
        print(f"\nSRM false alarms: {alarms}/{runs} at p<0.001")
        self.assertLessEqual(alarms, 8)   # expected 2; P(>8) is about 1e-4

    def test_rejects_unexpected_variants(self):
        with self.assertRaises(ValueError):
            ab.srm_test({"c": 10, "x": 3}, {"c": 50, "t": 50})


class DataAndCli(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()

    def tearDown(self):
        self.dir.cleanup()

    def _csv(self, name, header, rows):
        path = os.path.join(self.dir.name, name)
        with open(path, "w", newline="") as f:
            w = csv.writer(f)
            w.writerow(header)
            w.writerows(rows)
        return path

    def test_only_orders_at_or_after_the_first_exposure_count(self):
        exposures = self._csv("e.csv", ["user_id", "experiment_id", "variant", "ts"], [
            ["u1", "exp", "control", "2026-11-24T10:00:00Z"],
            ["u2", "exp", "control", "2026-11-24T10:00:00+00:00"],
            ["u3", "exp", "treatment", "2026-11-24T10:00:00Z"],
            ["u9", "other", "treatment", "2026-11-24T10:00:00Z"],   # another experiment: ignored
        ])
        orders = self._csv("o.csv", ["user_id", "order_id", "ts"], [
            ["u1", "o1", "2026-11-24T10:00:00Z"],    # same instant: counts
            ["u2", "o2", "2026-11-24T09:59:59Z"],    # before exposure: does not count
            ["u3", "o3", "2026-11-24T11:00:00Z"],
            ["u3", "o4", "2026-11-24T12:00:00Z"],    # second order: still one conversion
            ["u7", "o5", "2026-11-24T11:00:00Z"],    # never exposed: outside
        ])
        per_variant, outside = ab.summarize(ab.load_exposures(exposures, "exp"), ab.load_orders(orders))
        self.assertEqual(per_variant, {"control": {"users": 2, "converted": 1},
                                       "treatment": {"users": 1, "converted": 1}})
        self.assertEqual(outside, 1)   # u7 (u9 was exposed to another experiment but has no order)

    def test_timestamps_as_java_and_postgresql_write_them(self):
        # Review finding S3: Python 3.9's fromisoformat rejects all but the first two forms.
        expected = ab._ts("2026-11-24T10:00:00.123456+00:00")
        for text in ("2026-11-24T10:00:00.123456Z",           # Instant.toString on macOS (microseconds)
                     "2026-11-24T10:00:00.123456789Z",        # Instant.toString on Linux (nanoseconds), truncated
                     "2026-11-24 10:00:00.123456+00",         # psql text output
                     "2026-11-24T15:30:00.123456+05:30",      # another offset, same instant
                     "2026-11-24T10:00:00.1234560+0000"):
            with self.subTest(text=text):
                self.assertEqual(ab._ts(text), expected)
        self.assertEqual(ab._ts("2026-11-24T10:00:00Z"), ab._ts("2026-11-24T10:00:00.000000+00:00"))
        with self.assertRaises(ValueError):
            ab._ts("24/11/2026 10:00")

    def test_a_user_in_two_variants_is_a_data_error(self):
        exposures = self._csv("e.csv", ["user_id", "experiment_id", "variant", "ts"], [
            ["u1", "exp", "control", "2026-11-24T10:00:00Z"],
            ["u1", "exp", "treatment", "2026-11-24T10:05:00Z"]])
        with self.assertRaises(ValueError):
            ab.load_exposures(exposures, "exp")

    def test_cli_exits_2_and_says_not_trustworthy_on_srm(self):
        rows = [[f"c{i}", "exp", "control", "2026-11-24T10:00:00Z"] for i in range(600)]
        rows += [[f"t{i}", "exp", "treatment", "2026-11-24T10:00:00Z"] for i in range(400)]
        exposures = self._csv("e.csv", ["user_id", "experiment_id", "variant", "ts"], rows)
        orders = self._csv("o.csv", ["user_id", "order_id", "ts"], [["c1", "o1", "2026-11-24T11:00:00Z"]])
        out = io.StringIO()
        with redirect_stdout(out):
            code = ab.main(["--exposures", exposures, "--orders", orders, "--experiment", "exp",
                            "--expected", "control=50,treatment=50"])
        self.assertEqual(code, 2)
        self.assertIn("NOT TRUSTWORTHY", out.getvalue())
        self.assertIn("SYNTHETIC", out.getvalue())

    def _run(self, exposure_rows, expected):
        exposures = self._csv("e.csv", ["user_id", "experiment_id", "variant", "ts"], exposure_rows)
        orders = self._csv("o.csv", ["user_id", "order_id", "ts"], [])
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), contextlib.redirect_stderr(err):
            code = ab.main(["--exposures", exposures, "--orders", orders, "--experiment", "exp",
                            "--expected", expected])
        return code, out.getvalue(), err.getvalue()

    def test_an_empty_arm_is_reported_as_srm_not_a_crash(self):
        # Review finding S1: the most extreme SRM used to raise inside the z-test and exit 1 with a traceback.
        rows = [[f"c{i}", "exp", "control", "2026-11-24T10:00:00Z"] for i in range(30)]
        code, out, _ = self._run(rows, "control=50,treatment=50")
        self.assertEqual(code, 2)                       # 30 vs 0: chi2 = 30, p about 4e-8
        self.assertIn("SRM DETECTED", out)
        self.assertIn("not compared", out)
        # With 2 users, 2 vs 0 is not statistically surprising (chi2 = 2, p = 0.16): no SRM, but still no crash.
        code, out, _ = self._run(rows[:2], "control=50,treatment=50")
        self.assertEqual(code, 0)
        self.assertIn("not compared", out)

    def test_a_variant_missing_from_expected_is_an_error_not_silently_dropped(self):
        # Review finding S2: 400 users of treatment-b used to vanish and the report said "no SRM".
        rows = [[f"{v}{i}", "exp", v, "2026-11-24T10:00:00Z"] for v in ("control", "treatment") for i in range(5)]
        rows.append(["x1", "exp", "treatment-b", "2026-11-24T10:00:00Z"])
        code, out, err = self._run(rows, "control=50,treatment=50")
        self.assertEqual(code, 1)
        self.assertIn("treatment-b", err)

    def test_cli_exits_0_without_srm(self):
        rows = [[f"c{i}", "exp", "control", "2026-11-24T10:00:00Z"] for i in range(500)]
        rows += [[f"t{i}", "exp", "treatment", "2026-11-24T10:00:00Z"] for i in range(500)]
        exposures = self._csv("e.csv", ["user_id", "experiment_id", "variant", "ts"], rows)
        orders = self._csv("o.csv", ["user_id", "order_id", "ts"], [])
        with redirect_stdout(io.StringIO()):
            code = ab.main(["--exposures", exposures, "--orders", orders, "--experiment", "exp",
                            "--expected", "control=50,treatment=50", "--json"])
        self.assertEqual(code, 0)


if __name__ == "__main__":
    unittest.main()
