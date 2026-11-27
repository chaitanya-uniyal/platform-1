#!/usr/bin/env python3
"""Phase 8: summarise repeated runs per arm, and say whether a difference is larger than the noise.

Usage: aggregate.py <results-dir> <prefix-A> [<prefix-B>]
  e.g. aggregate.py infra/k6/results base-A-r base-B-r

For each arm: the VALID runs only (INVALID ones are listed and excluded), and for each measure the median and the
min-max range. Client latency comes from k6 (exact percentiles), server values from <run>-server.json.
With two arms, a difference is reported as "real" only if the two min-max ranges do not overlap; otherwise
"within noise". That is deliberately conservative for 3-5 runs per arm.
Standard library only.
"""
import glob
import json
import os
import statistics
import sys

MEASURES = [
    ("client p50 ms", lambda k, s: k["metrics"]["http_req_duration{scenario:measure}"]["values"]["med"]),
    ("client p95 ms", lambda k, s: k["metrics"]["http_req_duration{scenario:measure}"]["values"]["p(95)"]),
    ("client p99 ms", lambda k, s: k["metrics"]["http_req_duration{scenario:measure}"]["values"]["p(99)"]),
    ("client p99.9 ms", lambda k, s: k["metrics"]["http_req_duration{scenario:measure}"]["values"]["p(99.9)"]),
    ("throughput /s", lambda k, s: k["meta"]["throughput_per_s"]),
    ("error rate", lambda k, s: k["metrics"]["http_req_failed{scenario:measure}"]["values"]["rate"]),
    ("server mean ms", lambda k, s: s["values"]["server_mean_ms"]),
    ("service method mean ms", lambda k, s: s["values"]["service_method_mean_ms"]),
    ("cache miss ratio", lambda k, s: s["values"]["miss_ratio"]),
    ("redis GET mean ms", lambda k, s: s["values"]["redis_get_mean_ms"]),
    ("app CPU ms / request", lambda k, s: s["values"]["app_cpu_ms_per_request"]),
    ("alloc MB/s", lambda k, s: s["values"]["alloc_mb_per_s"]),
]

# Over ALL runs, VALID or not: a stall is what makes a run INVALID (dropped iterations), so comparing stalls over the
# VALID runs only would compare the arms on the runs that happened not to stall.
STALL_MEASURES = [
    ("dropped iterations", lambda k, s: k["metrics"].get("dropped_iterations{scenario:measure}", {})
        .get("values", {}).get("count", 0)),
    ("client p99 ms", lambda k, s: k["metrics"]["http_req_duration{scenario:measure}"]["values"]["p(99)"]),
    ("client p99.9 ms", lambda k, s: k["metrics"]["http_req_duration{scenario:measure}"]["values"]["p(99.9)"]),
    ("client max ms", lambda k, s: k["metrics"]["http_req_duration{scenario:measure}"]["values"]["max"]),
    ("tomcat threads max", lambda k, s: s["values"]["tomcat_current_max_sampled"]),
    ("app CPU ms / request", lambda k, s: s["values"]["app_cpu_ms_per_request"]),
]


def load(results, prefix):
    runs, invalid = [], []
    for path in sorted(glob.glob(os.path.join(results, prefix + "*-server.json"))):
        run = os.path.basename(path)[: -len("-server.json")]
        server = json.load(open(path))
        k6 = json.load(open(os.path.join(results, run + ".json")))
        (runs if server["valid"] else invalid).append((run, k6, server))
    return runs, invalid


def stats(runs, fn):
    xs = []
    for _, k, s in runs:
        try:
            x = fn(k, s)
        except (KeyError, TypeError):
            x = None
        if x is not None:
            xs.append(x)
    return (statistics.median(xs), min(xs), max(xs), len(xs)) if xs else None


def fmt(st):
    if st is None:
        return "n/a"
    med, lo, hi, n = st
    return f"{med:.3f} [{lo:.3f}-{hi:.3f}] n={n}"


def main():
    results, prefixes = sys.argv[1], sys.argv[2:]
    arms, everything = [], []
    for p in prefixes:
        runs, invalid = load(results, p)
        arms.append(runs)
        everything.append(runs + invalid)
        print(f"arm {p}: {len(runs)} valid: {', '.join(r for r, _, _ in runs) or '-'}")
        for r, _, s in invalid:
            print(f"  excluded INVALID {r}: {' | '.join(s['reasons'])}")
    print()
    table(prefixes, arms, MEASURES)
    print("\nall runs, VALID and INVALID:")
    table(prefixes, everything, STALL_MEASURES)


def table(prefixes, arms, measures):
    header = f"{'measure':24}" + "".join(f"{p:>36}" for p in prefixes) + ("   verdict" if len(arms) == 2 else "")
    print(header)
    for label, fn in measures:
        sts = [stats(a, fn) for a in arms]
        row = f"{label:24}" + "".join(f"{fmt(st):>36}" for st in sts)
        if len(sts) == 2 and all(sts):
            (ma, la, ha, _), (mb, lb, hb, _) = sts
            change = (mb - ma) / ma * 100 if ma else float("nan")
            real = hb < la or lb > ha   # the two min-max ranges do not overlap
            row += f"   {change:+.1f}% {'real' if real else 'within noise'}"
        print(row)


if __name__ == "__main__":
    main()
