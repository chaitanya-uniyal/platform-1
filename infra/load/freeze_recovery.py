#!/usr/bin/env python3
"""Phase 8 failure experiment: how fast does the app recover from an injected freeze (run.sh FREEZE_MS)?

Usage: freeze_recovery.py <results-dir> <run-prefix> [<run-prefix> ...]   e.g. ... frz-A-r frz-B-r
For each run with a <run>-freeze.txt, from Prometheus (k6's native histograms, pushed about every 5 s) and docker stats:
  - client requests over 50 ms: before the freeze, from the pause to 15 s after the unpause (the freeze itself:
    about one per k6 connection stuck in the pause), and the rest of the window (stalls of the app's own);
  - recovery: from the unpause to the first of 3 consecutive k6 pushes with at most 10 slow requests each (about
    0.07% of a push's ~15,000 requests at 3,000/s), "not recovered" if that never happens in the window. A fixed
    criterion, the same for every arm: "back to the pre-freeze level" was tried first and is unfair, because a build
    with no slow requests before the freeze must then reach exactly zero;
  - app CPU share of its core before the freeze and from 10 s after it; Tomcat threads at the end; k6 dropped, p99, max.
Then the median per prefix.

CLIENT side on purpose. The first version counted slow requests from the server histogram and called the last
scrape with any slow request "recovery". Both were wrong (Phase 8 notes): a single stray slow request read as "not
recovered", and the server count is biased toward a small Tomcat pool, whose backlog waits in the socket and accept
queue, before Tomcat's timer starts. Native-histogram counts are estimates: a bucket that straddles 50 ms is split
by interpolation. Standard library only.
"""
import json
import os
import statistics
import sys
import urllib.parse
import urllib.request

PROMETHEUS = os.environ.get("PROMETHEUS_URL", "http://localhost:9090")   # another stack: fresh_volume_check.sh
PROJECT = os.environ.get("COMPOSE_PROJECT_NAME", "infra")   # container names are <project>-<service>-1
APP_CONTAINER = f"{PROJECT}-app-1"
THRESHOLD_S = 0.05
STABLE_PUSHES = 3
STABLE_SLOW = 10   # slow requests per push that still count as recovered


def range_query(expr, start, end, step=1):
    url = f"{PROMETHEUS}/api/v1/query_range?" + urllib.parse.urlencode(
        {"query": expr, "start": start, "end": end, "step": step})
    with urllib.request.urlopen(url, timeout=10) as res:
        data = json.load(res)["data"]["result"]
    return {float(t): float(v) for t, v in data[0]["values"]} if data else {}


def client_slow(run, start, end):
    """[(push time, slow requests since the previous push)] from k6's cumulative native histogram."""
    sel = f'sum(k6_http_req_duration_seconds{{testid="{run}",scenario="measure"}})'
    count = range_query(f"histogram_count({sel})", start, end)
    slow = range_query(f"histogram_count({sel}) * (1 - histogram_fraction(0, {THRESHOLD_S}, {sel}))", start, end)
    ts = sorted(t for t in count if t in slow)
    pushes = [t for i, t in enumerate(ts) if i == 0 or count[t] != count[ts[i - 1]]]   # values change on a push
    return [(t, slow[t] - slow[p]) for p, t in zip(pushes, pushes[1:])]


def app_cpu(stats_file, start, end):
    xs = []
    for line in open(stats_file):
        f = line.split()
        if len(f) > 2 and f[1] == APP_CONTAINER and start <= int(f[0]) <= end and f[2].endswith("%"):
            xs.append(float(f[2][:-1]) / 100)
    return statistics.mean(xs) if xs else None


def one(results, run):
    t0, t1, t2 = map(float, open(os.path.join(results, run + "-freeze.txt")).read().split())
    window = json.load(open(os.path.join(results, run + "-server.json")))["window"]
    start, end = window["start"], window["end"]
    k6 = json.load(open(os.path.join(results, run + ".json")))
    dur = k6["metrics"]["http_req_duration{scenario:measure}"]["values"]
    dropped = k6["metrics"].get("dropped_iterations{scenario:measure}", {}).get("values", {}).get("count", 0)
    pushes = client_slow(run, start - 60, end + 15)
    before = [n for t, n in pushes if start < t <= t0]
    during = sum(n for t, n in pushes if t0 < t <= t2 + 15)
    rest = sum(n for t, n in pushes if t2 + 15 < t <= end + 5)
    after = [(t, n) for t, n in pushes if t > t2 and t <= end + 5]
    recovery = float("inf")
    for i in range(len(after) - STABLE_PUSHES + 1):
        if all(n <= STABLE_SLOW for _, n in after[i:i + STABLE_PUSHES]):
            recovery = max(0.0, after[i][0] - t2)
            break
    threads = range_query("max(tomcat_threads_current_threads)", start, end + 5, 5)
    stats = os.path.join(results, run + "-docker-stats.txt")
    return {
        "run": run, "freeze_ms": ((t2 - t1) * 1000, (t2 - t0) * 1000), "slow_before": sum(before),
        "slow_freeze": during, "slow_rest": rest, "recovery_s": recovery,
        "cpu_before": app_cpu(stats, start, t0), "cpu_after": app_cpu(stats, t2 + 10, end),
        "threads_end": threads[max(threads)] if threads else None, "dropped": dropped,
        "p99": dur["p(99)"], "max": dur["max"],
    }


def fmt_rec(r):
    return "not recovered" if r == float("inf") else f"{r:.0f} s"


def main():
    results, prefixes = sys.argv[1], sys.argv[2:]
    print(f"client requests over {THRESHOLD_S * 1000:.0f} ms (k6 native histograms, estimates); recovery = unpause to the "
          f"first of {STABLE_PUSHES} pushes with at most {STABLE_SLOW} slow requests each")
    print(f"{'run':16} {'freeze ms':>11} {'slow before':>11} {'freeze..+15s':>12} {'rest':>7} {'recovery':>14} "
          f"{'CPU before':>10} {'CPU after':>9} {'threads':>7} {'dropped':>7} {'p99 ms':>8} {'max ms':>8}")
    for p in prefixes:
        rows = [one(results, f[: -len("-freeze.txt")]) for f in sorted(os.listdir(results))
                if f.startswith(p) and f.endswith("-freeze.txt")]
        for r in rows:
            print(f"{r['run']:16} {r['freeze_ms'][0]:5.0f}-{r['freeze_ms'][1]:<5.0f} {r['slow_before']:11.0f} "
                  f"{r['slow_freeze']:12.0f} {r['slow_rest']:7.0f} {fmt_rec(r['recovery_s']):>14} "
                  f"{r['cpu_before'] or float('nan'):10.2f} {r['cpu_after'] or float('nan'):9.2f} "
                  f"{r['threads_end'] or float('nan'):7.0f} {r['dropped']:7.0f} {r['p99']:8.2f} {r['max']:8.1f}")
        if rows:
            def med(k):
                return statistics.median(r[k] for r in rows if r[k] is not None)
            print(f"{p + ' median':16} {'':11} {med('slow_before'):11.0f} {med('slow_freeze'):12.0f} "
                  f"{med('slow_rest'):7.0f} {fmt_rec(med('recovery_s')):>14} {med('cpu_before'):10.2f} "
                  f"{med('cpu_after'):9.2f} {med('threads_end'):7.0f} {med('dropped'):7.0f} {med('p99'):8.2f} "
                  f"{med('max'):8.1f}\n")


if __name__ == "__main__":
    main()
