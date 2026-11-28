#!/usr/bin/env python3
"""Phase 8: per-step numbers for a MODE=ramp run, from Prometheus.

Usage: ramp_steps.py <k6-summary.json> <server.json>     (both written by run.sh)

STAGES alternate a short climb and a hold ("400:15s,400:30s,..."): each stage whose target equals the previous one's
is a HOLD at that rate, and only holds are reported, skipping their first 5 s. For each hold: the rate the server
received, the client p50/p99 from k6's native histograms (bucket estimates, testid-filtered), the server mean, the
requests k6 could not start (dropped), the error count and the app's CPU. The knee is where the server stops
receiving the offered rate, k6 starts dropping, or p99 leaves the SLO. A whole ramp run is INVALID by design once it
drops; these per-step numbers are how it is read. Standard library only.
"""
import json
import os
import math
import re
import sys
import urllib.parse
import urllib.request

PROMETHEUS = os.environ.get("PROMETHEUS_URL", "http://localhost:9090")   # another stack: fresh_volume_check.sh
EVAL = 'uri="/v1/discounts/evaluate"'


def seconds(spec):
    m = re.fullmatch(r"(\d+)(s|m)", spec)
    return int(m.group(1)) * (60 if m.group(2) == "m" else 1)


def scalar(expr, at):
    url = PROMETHEUS + "/api/v1/query?" + urllib.parse.urlencode({"query": expr, "time": at})
    with urllib.request.urlopen(url, timeout=10) as res:
        result = json.load(res)["data"]["result"]
    if not result:
        return None
    x = float(result[0]["value"][1])
    return None if math.isnan(x) else x


def main():
    k6 = json.load(open(sys.argv[1]))
    server = json.load(open(sys.argv[2]))
    meta = k6["meta"]
    stages = [(int(t), seconds(d)) for t, d in (s.split(":") for s in meta["stages"].split(","))]
    t = server["window"]["start"]
    testid = meta["run"]
    prev = None
    print(f"{'rate':>6} {'server rps':>10} {'k6 p50 ms':>9} {'k6 p99 ms':>9} {'srv mean ms':>11} {'dropped':>8} "
          f"{'non-2xx':>8} {'app cpu':>8} {'pool busy':>9}")
    for target, length in stages:
        if target == prev and length > 10:
            a, b = t + 5, t + length
            w = f"{int(b - a)}s"
            k = f'testid="{testid}"'
            rps = scalar(f"sum(increase(http_server_requests_seconds_count{{{EVAL}}}[{w}])) / {b - a}", b)
            p = lambda q: scalar(f"histogram_quantile({q}, sum(rate(k6_http_req_duration_seconds{{{k}}}[{w}])))", b)
            mean = scalar(f"sum(increase(http_server_requests_seconds_sum{{{EVAL}}}[{w}])) / "
                          f"sum(increase(http_server_requests_seconds_count{{{EVAL}}}[{w}]))", b)
            dropped = scalar(f"sum(increase(k6_dropped_iterations_total{{{k}}}[{w}])) or vector(0)", b)
            errors = scalar(f'sum(increase(http_server_requests_seconds_count{{{EVAL},outcome!="SUCCESS"}}[{w}])) or vector(0)', b)
            cpu = scalar(f"avg_over_time(process_cpu_usage[{w}])", b)
            pool = scalar(f"sum(increase(hikaricp_connections_usage_seconds_sum[{w}])) / {b - a}", b)
            f = lambda x, n=2: "n/a" if x is None else f"{x:.{n}f}"
            p50, p99 = p(0.5), p(0.99)
            print(f"{target:>6} {f(rps, 1):>10} {f(p50 and p50 * 1000):>9} {f(p99 and p99 * 1000):>9} "
                  f"{f(mean and mean * 1000, 3):>11} {f(dropped, 0):>8} {f(errors, 0):>8} {f(cpu):>8} {f(pool, 3):>9}")
        t += length
        prev = target


if __name__ == "__main__":
    main()
