#!/usr/bin/env python3
"""A/B test analysis for the discount service (Initiative 1, Phase 6). Python 3.9+, standard library only.

Joins the exposure log with orders, then:
  1. Sample-ratio-mismatch (SRM) check: a chi-square goodness-of-fit test of the observed users per variant against
     the split the experiment really allocates. If it fails, the arms are not comparable and the conversion result is
     reported as NOT TRUSTWORTHY (exit code 2).
  2. Conversion per variant, and for every non-control variant a two-proportion z-test against control:
     pooled standard error for the test, unpooled standard error for the confidence interval of the difference.

A user converts if they have at least one order at or after their first exposure; orders before exposure cannot
have been caused by the variant. Users with orders but no exposure are not in the experiment and are ignored.

Usage:
  python3 ab_analysis.py --exposures exposures.csv --orders orders.csv \
      --experiment first-order-pct --expected control=50,treatment=50 --control control

  exposures.csv: user_id,experiment_id,variant,ts   (ts in ISO-8601, as exported from exposure_log)
  orders.csv:    user_id,order_id,ts
  --expected:    variant=share pairs; use the bucket counts the service allocates (Experiment.bucketsPerVariant),
                 which can differ from the nominal weights at partial traffic.

Exit codes: 0 = analysed, no SRM; 2 = SRM detected (result not trustworthy); 1 = input error (for example a variant
in the data that --expected does not name, or an unreadable timestamp).
"""
import argparse
import csv
import json
import math
import re
import sys
from datetime import datetime
from statistics import NormalDist

_EPS = 1e-15
_TINY = 1e-300
_STD_NORMAL = NormalDist()


# ---------------------------------------------------------------------------------------------------------------------
# Distributions
# ---------------------------------------------------------------------------------------------------------------------

def _gamma_series(a, x):
    """Regularized lower incomplete gamma P(a, x) by its power series; converges fast for x < a + 1."""
    term = total = 1.0 / a
    ap = a
    for _ in range(10_000):
        ap += 1.0
        term *= x / ap
        total += term
        if abs(term) < abs(total) * _EPS:
            break
    return total * math.exp(-x + a * math.log(x) - math.lgamma(a))


def _gamma_continued_fraction(a, x):
    """Regularized upper incomplete gamma Q(a, x) by a continued fraction (modified Lentz); for x >= a + 1."""
    b = x + 1.0 - a
    c = 1.0 / _TINY
    d = 1.0 / b
    h = d
    for i in range(1, 10_000):
        an = -i * (i - a)
        b += 2.0
        d = an * d + b
        d = _TINY if abs(d) < _TINY else d
        c = b + an / c
        c = _TINY if abs(c) < _TINY else c
        d = 1.0 / d
        delta = d * c
        h *= delta
        if abs(delta - 1.0) < _EPS:
            break
    return math.exp(-x + a * math.log(x) - math.lgamma(a)) * h


def chi2_sf(x, df):
    """P(X >= x) for a chi-square distribution with df degrees of freedom."""
    if df <= 0:
        raise ValueError("df must be positive")
    if x <= 0:
        return 1.0
    a, half = df / 2.0, x / 2.0
    if half < a + 1.0:
        return max(0.0, 1.0 - _gamma_series(a, half))
    return _gamma_continued_fraction(a, half)


def normal_two_sided_p(z):
    return math.erfc(abs(z) / math.sqrt(2.0))


# ---------------------------------------------------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------------------------------------------------

def srm_test(observed, expected_shares):
    """Chi-square goodness of fit. observed: {variant: users}; expected_shares: {variant: share}. Returns a dict."""
    if set(observed) - set(expected_shares):
        raise ValueError(f"variants with users but no expected share: {sorted(set(observed) - set(expected_shares))}")
    total = sum(observed.values())
    share_total = sum(expected_shares.values())
    if total == 0:
        raise ValueError("no exposed users")
    stat = 0.0
    expected_counts = {}
    for variant, share in expected_shares.items():
        expected = total * share / share_total
        expected_counts[variant] = expected
        stat += (observed.get(variant, 0) - expected) ** 2 / expected
    df = len(expected_shares) - 1
    return {"chi2": stat, "df": df, "p_value": chi2_sf(stat, df), "expected": expected_counts}


def two_proportion_z_test(conv_a, n_a, conv_b, n_b, alpha=0.05):
    """B versus A. z and p use the pooled standard error (H0: equal rates); the CI uses the unpooled one."""
    if min(n_a, n_b) <= 0:
        raise ValueError("both groups need at least one user")
    p_a, p_b = conv_a / n_a, conv_b / n_b
    pooled = (conv_a + conv_b) / (n_a + n_b)
    se_pooled = math.sqrt(pooled * (1 - pooled) * (1 / n_a + 1 / n_b))
    diff = p_b - p_a
    if se_pooled == 0:
        z, p_value = 0.0, 1.0   # both rates 0% or both 100%: no evidence of a difference
    else:
        z = diff / se_pooled
        p_value = normal_two_sided_p(z)
    se_diff = math.sqrt(p_a * (1 - p_a) / n_a + p_b * (1 - p_b) / n_b)
    z_crit = _STD_NORMAL.inv_cdf(1 - alpha / 2)
    return {
        "rate_a": p_a, "rate_b": p_b, "diff": diff,
        "relative_lift": diff / p_a if p_a > 0 else None,
        "z": z, "p_value": p_value,
        "ci_low": diff - z_crit * se_diff, "ci_high": diff + z_crit * se_diff,
        "significant": p_value < alpha,
    }


# ---------------------------------------------------------------------------------------------------------------------
# Data
# ---------------------------------------------------------------------------------------------------------------------

_TS = re.compile(r"^(?P<base>\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2})(?:\.(?P<frac>\d+))?"
                 r"(?P<tz>Z|[+-]\d{2}(?::?\d{2})?)?$")


def _ts(value):
    """ISO-8601 timestamps as Java and PostgreSQL write them. Python 3.9's fromisoformat accepts neither a trailing "Z",
    nor more than 6 fraction digits (Java's Instant.toString prints 9 on Linux), nor "+00" (psql's text output)."""
    m = _TS.match(value.strip())
    if not m:
        raise ValueError(f"unrecognised timestamp {value!r}")
    frac = (m.group("frac") or "")[:6].ljust(6, "0")   # truncate to microseconds
    tz = m.group("tz") or "+00:00"
    if tz == "Z":
        tz = "+00:00"
    elif len(tz) == 3:
        tz += ":00"
    elif ":" not in tz:
        tz = tz[:3] + ":" + tz[3:]
    return datetime.fromisoformat(f"{m.group('base')}.{frac}{tz}")


def load_exposures(path, experiment_id):
    """First exposure per user: {user_id: (variant, ts)}. A user seen in two variants is a data error."""
    first = {}
    with open(path, newline="") as f:
        for row in csv.DictReader(f):
            if row["experiment_id"] != experiment_id:
                continue
            user, variant, ts = row["user_id"], row["variant"], _ts(row["ts"])
            if user in first and first[user][0] != variant:
                raise ValueError(f"user {user} exposed to two variants ({first[user][0]}, {variant})")
            if user not in first or ts < first[user][1]:
                first[user] = (variant, ts)
    return first


def load_orders(path):
    """{user_id: [order timestamps]}"""
    orders = {}
    with open(path, newline="") as f:
        for row in csv.DictReader(f):
            orders.setdefault(row["user_id"], []).append(_ts(row["ts"]))
    return orders


def summarize(exposures, orders):
    """{variant: {"users": n, "converted": k}}, plus the number of ordering users outside the experiment."""
    per_variant = {}
    for user, (variant, exposed_at) in exposures.items():
        stats = per_variant.setdefault(variant, {"users": 0, "converted": 0})
        stats["users"] += 1
        if any(ts >= exposed_at for ts in orders.get(user, ())):
            stats["converted"] += 1
    outside = sum(1 for user in orders if user not in exposures)
    return per_variant, outside


def analyze(per_variant, expected_shares, control, alpha=0.05, srm_alpha=0.001):
    """Raises ValueError if the data has a variant that --expected does not name (wrong config or wrong data)."""
    if control not in expected_shares:
        raise ValueError(f"control variant {control!r} is not in --expected")
    # Every variant in the data takes part, so an unexpected one is an error, not silently ignored.
    observed = {v: s["users"] for v, s in per_variant.items()}
    for v in expected_shares:
        observed.setdefault(v, 0)
    srm = srm_test(observed, expected_shares)
    srm["detected"] = srm["p_value"] < srm_alpha
    comparisons = {}
    c = per_variant.get(control, {"users": 0, "converted": 0})
    for variant in expected_shares:
        if variant == control:
            continue
        t = per_variant.get(variant, {"users": 0, "converted": 0})
        if c["users"] == 0 or t["users"] == 0:
            comparisons[variant] = None   # an empty arm: nothing to compare (and SRM has already failed)
            continue
        comparisons[variant] = two_proportion_z_test(c["converted"], c["users"], t["converted"], t["users"], alpha)
    return {"srm": srm, "comparisons": comparisons, "alpha": alpha, "srm_alpha": srm_alpha}


# ---------------------------------------------------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------------------------------------------------

def _parse_expected(text):
    shares = {}
    for part in text.split(","):
        name, _, value = part.partition("=")
        if not name or not value:
            raise argparse.ArgumentTypeError(f"expected variant=share, got {part!r}")
        shares[name.strip()] = float(value)
        if shares[name.strip()] <= 0:
            raise argparse.ArgumentTypeError(f"share for {name!r} must be positive")
    return shares


def _report(per_variant, outside, result, control):
    lines = ["SYNTHETIC DATA: this shows the mechanism, not a business result.", ""]
    lines.append(f"{'variant':<14}{'users':>9}{'converted':>11}{'rate':>9}")
    for variant in result["srm"]["expected"]:
        s = per_variant.get(variant, {"users": 0, "converted": 0})
        rate = s["converted"] / s["users"] if s["users"] else float("nan")
        lines.append(f"{variant:<14}{s['users']:>9}{s['converted']:>11}{rate:>9.4f}")
    lines.append(f"(users with orders but no exposure, ignored: {outside})")
    srm = result["srm"]
    lines.append("")
    expected = ", ".join(f"{v}={e:.1f}" for v, e in srm["expected"].items())
    lines.append(f"SRM check: chi2={srm['chi2']:.3f} df={srm['df']} p={srm['p_value']:.3g} (expected {expected})")
    if srm["detected"]:
        lines.append(f"SRM DETECTED (p < {result['srm_alpha']}): the arms are not comparable. "
                     "The comparison below is NOT TRUSTWORTHY; find the cause first.")
    else:
        lines.append(f"SRM: none detected at p < {result['srm_alpha']}.")
    for variant, t in result["comparisons"].items():
        if t is None:
            lines.append("")
            lines.append(f"{variant} vs {control}: not compared, one of the arms has no exposed users")
            continue
        lift = "n/a" if t["relative_lift"] is None else f"{t['relative_lift']:+.1%}"
        conf = 1 - result["alpha"]
        lines.append("")
        lines.append(f"{variant} vs {control}: diff={t['diff']:+.4f} ({lift} relative), "
                     f"{conf:.0%} CI [{t['ci_low']:+.4f}, {t['ci_high']:+.4f}], z={t['z']:.3f}, p={t['p_value']:.3g}")
        lines.append(f"  -> {'significant' if t['significant'] else 'not significant'} at alpha={result['alpha']}")
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--exposures", required=True)
    parser.add_argument("--orders", required=True)
    parser.add_argument("--experiment", required=True)
    parser.add_argument("--expected", required=True, type=_parse_expected)
    parser.add_argument("--control", default="control")
    parser.add_argument("--alpha", type=float, default=0.05)
    parser.add_argument("--srm-alpha", type=float, default=0.001)
    parser.add_argument("--json", action="store_true", help="print the result as JSON instead of a report")
    args = parser.parse_args(argv)

    try:
        exposures = load_exposures(args.exposures, args.experiment)
        per_variant, outside = summarize(exposures, load_orders(args.orders))
        result = analyze(per_variant, args.expected, args.control, args.alpha, args.srm_alpha)
    except (ValueError, OSError, KeyError) as e:   # bad data, unreadable file, missing CSV column
        print(f"ERROR: {e}", file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps({"variants": per_variant, "outside": outside, **result}, indent=2, default=str))
    else:
        print(_report(per_variant, outside, result, args.control))
    return 2 if result["srm"]["detected"] else 0


if __name__ == "__main__":
    sys.exit(main())
