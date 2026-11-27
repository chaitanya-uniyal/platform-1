#!/usr/bin/env python3
"""Phase 8 failure experiment: how fast does the app recover from an injected freeze (run.sh FREEZE_MS)?

Usage: freeze_recovery.py <results-dir> <run-prefix> [<run-prefix> ...]   e.g. ... frz-A-r frz-B-r
For each run with a <run>-freeze.txt, from Prometheus (5 s scrapes) and docker stats:
  - slow: requests over 50 ms (from the histogram buckets) before the freeze and after it;
  - recovery: from the unpause to the last scrape that still counted a slow request (at 5 s resolution, so
    "<= 5 s" means at most one scrape); "not recovered" if slow requests were still finishing in the last 10 s;
  - app CPU share of its core before the freeze and from 10 s after it to the end of the window;
  - Tomcat threads at the end; k6 dropped iterations, p99 and max over the whole window.
Then the median per prefix. Standard library only; uses stall_timeline.py's Prometheus helpers.
"""
import json
import os
import statistics
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from stall_timeline import STEP, URI, bucket_bound, le_label, series  # noqa: E402

THRESHOLD_S = 0.05


def app_cpu(stats_file, start, end):
    xs = []
    for line in open(stats_file):
        f = line.split()
        if len(f) > 2 and f[1] == "infra-app-1" and start <= int(f[0]) <= end and f[2].endswith("%"):
            xs.append(float(f[2][:-1]) / 100)
    return statistics.mean(xs) if xs else None


def one(results, run):
    t0, t1, t2 = map(float, open(os.path.join(results, run + "-freeze.txt")).read().split())
    window = json.load(open(os.path.join(results, run + "-server.json")))["window"]
    start, end = window["start"], window["end"]
    k6 = json.load(open(os.path.join(results, run + ".json")))
    dur = k6["metrics"]["http_req_duration{scenario:measure}"]["values"]
    dropped = k6["metrics"].get("dropped_iterations{scenario:measure}", {}).get("values", {}).get("count", 0)
    le = bucket_bound(THRESHOLD_S)
    total = series(f"sum(http_server_requests_seconds_count{{{URI}}})", start - STEP, end + STEP)
    fast = series(f'sum(http_server_requests_seconds_bucket{{{URI},le="{le_label(le)}"}})', start - STEP, end + STEP)
    threads = series("max(tomcat_threads_current_threads)", start, end + STEP)
    ts = sorted(t for t in total if t in fast)
    slow = {t: (total[t] - fast[t]) - (total[p] - fast[p]) for p, t in zip(ts, ts[1:])}
    before = sum(n for t, n in slow.items() if start < t <= t0)
    after = {t: n for t, n in slow.items() if t > t2 - STEP and t <= end + STEP and n > 0}
    last = max(after, default=None)
    if last is None:
        recovery = 0.0
    elif last >= end - 10:
        recovery = float("inf")
    else:
        recovery = max(0.0, last - t2)
    stats = os.path.join(results, run + "-docker-stats.txt")
    return {
        "run": run, "freeze_ms": ((t2 - t1) * 1000, (t2 - t0) * 1000), "slow_before": before,
        "slow_after": sum(after.values()), "recovery_s": recovery,
        "cpu_before": app_cpu(stats, start, t0), "cpu_after": app_cpu(stats, t2 + 10, end),
        "threads_end": threads[max(threads)] if threads else None, "dropped": dropped,
        "p99": dur["p(99)"], "max": dur["max"],
    }


def fmt_rec(r):
    return "not recovered" if r == float("inf") else f"<= {max(r, STEP):.0f} s" if r > 0 else "none slow"


def main():
    results, prefixes = sys.argv[1], sys.argv[2:]
    print(f"{'run':16} {'freeze ms':>11} {'slow before':>11} {'slow after':>10} {'recovery':>14} "
          f"{'CPU before':>10} {'CPU after':>9} {'threads':>7} {'dropped':>7} {'p99 ms':>8} {'max ms':>8}")
    for p in prefixes:
        rows = []
        for f in sorted(os.listdir(results)):
            if f.startswith(p) and f.endswith("-freeze.txt"):
                rows.append(one(results, f[: -len("-freeze.txt")]))
        for r in rows:
            print(f"{r['run']:16} {r['freeze_ms'][0]:5.0f}-{r['freeze_ms'][1]:<5.0f} {r['slow_before']:11.0f} "
                  f"{r['slow_after']:10.0f} {fmt_rec(r['recovery_s']):>14} {r['cpu_before'] or float('nan'):10.2f} "
                  f"{r['cpu_after'] or float('nan'):9.2f} {r['threads_end'] or float('nan'):7.0f} {r['dropped']:7.0f} "
                  f"{r['p99']:8.2f} {r['max']:8.1f}")
        if rows:
            med = lambda k: statistics.median(r[k] for r in rows if r[k] is not None)  # noqa: E731
            print(f"{p + ' median':16} {'':11} {med('slow_before'):11.0f} {med('slow_after'):10.0f} "
                  f"{fmt_rec(med('recovery_s')):>14} {med('cpu_before'):10.2f} {med('cpu_after'):9.2f} "
                  f"{med('threads_end'):7.0f} {med('dropped'):7.0f} {med('p99'):8.2f} {med('max'):8.1f}\n")


if __name__ == "__main__":
    main()
