#!/usr/bin/env python3
"""Phase 8: server-side numbers for one k6 run, from Prometheus, over the run's MEASURED window only.

Usage: server_stats.py <k6-summary.json> <k6-end-epoch-seconds>   (called by run.sh)

The window: k6 reports how long the test ran (state.testRunDurationMs), so it started at end - duration; the measured
scenario starts WARMUP after that and lasts DURATION (MODE=steady), or is the whole test (MODE=ramp). The end time is
taken just after `docker compose run` returns, so the window is late by about the container's teardown (about 1 s);
with a 5 s scrape interval that is below the resolution anyway.

Standard library only. Prints JSON: {window, values, lines}.
"""
import json
import sys
import urllib.parse
import urllib.request

PROMETHEUS = "http://localhost:9090"
EVAL = 'uri="/v1/discounts/evaluate"'


def seconds(duration):
    unit = duration[-1]
    return int(duration[:-1]) * (60 if unit == "m" else 1)


def query(expr, at):
    url = PROMETHEUS + "/api/v1/query?" + urllib.parse.urlencode({"query": expr, "time": at})
    with urllib.request.urlopen(url, timeout=10) as res:
        body = json.load(res)
    if body.get("status") != "success":
        raise RuntimeError(f"Prometheus error for {expr}: {body}")
    return body["data"]["result"]


def scalar(expr, at):
    result = query(expr, at)
    return float(result[0]["value"][1]) if result else None


def by_label(expr, at, label):
    return {r["metric"].get(label, ""): float(r["value"][1]) for r in query(expr, at)}


def main():
    summary = json.load(open(sys.argv[1]))
    k6_end = float(sys.argv[2])
    meta = summary["meta"]
    run_s = summary["state"]["testRunDurationMs"] / 1000
    k6_start = k6_end - run_s
    if meta["mode"] == "steady":
        start = k6_start + seconds(meta["warmup"])
        length = seconds(meta["duration"])
    else:
        start, length = k6_start, run_s
    end = start + length
    w = f"{int(length)}s"

    def q(p, metric, extra=""):
        sel = f"{{{extra}}}" if extra else ""
        return scalar(f"histogram_quantile({p}, sum by (le) (increase({metric}_bucket{sel}[{w}])))", end)

    v = {
        "requests_per_s": scalar(f"sum(increase(http_server_requests_seconds_count{{{EVAL}}}[{w}])) / {length}", end),
        "non_2xx": scalar(f'sum(increase(http_server_requests_seconds_count{{{EVAL},outcome!="SUCCESS"}}[{w}]))', end) or 0.0,
        "server_ms": {f"p{int(p * 1000) / 10:g}": (q(p, "http_server_requests_seconds", EVAL) or 0) * 1000
                      for p in (0.5, 0.95, 0.99, 0.999)},
        "service_method_ms": {f"p{int(p * 100)}": (q(p, "discount_evaluate_seconds", 'path="precomputed"') or 0) * 1000
                              for p in (0.5, 0.99)},
        "entitlement_lookups": scalar(f"increase(entitlement_lookups_total[{w}])", end),
        "entitlement_loads": by_label(f"sum by (result) (increase(entitlement_cache_total[{w}]))", end, "result"),
        "redis_get_ms": {"p50": (q(0.5, "lettuce_command_completion_seconds", 'command="GET"') or 0) * 1000,
                         "p99": (q(0.99, "lettuce_command_completion_seconds", 'command="GET"') or 0) * 1000},
        "db_loads": scalar(f"sum(increase(entitlement_db_load_seconds_count[{w}]))", end),
        "db_load_p99_ms": (q(0.99, "entitlement_db_load_seconds") or 0) * 1000,
        "hikari_active_max": scalar(f"max_over_time(hikaricp_connections_active[{w}])", end),
        "hikari_pending_max": scalar(f"max_over_time(hikaricp_connections_pending[{w}])", end),
        "tomcat_busy_max": scalar(f"max_over_time(tomcat_threads_busy_threads[{w}])", end),
        "tomcat_current_max": scalar(f"max_over_time(tomcat_threads_current_threads[{w}])", end),
        "process_cpu_avg": scalar(f"avg_over_time(process_cpu_usage[{w}])", end),
        "gc_pause_s_per_s": scalar(f"sum(increase(jvm_gc_pause_seconds_sum[{w}])) / {length}", end),
        "gc_pauses": scalar(f"sum(increase(jvm_gc_pause_seconds_count[{w}]))", end),
        "alloc_mb_per_s": (scalar(f"sum(increase(jvm_gc_memory_allocated_bytes_total[{w}])) / {length}", end) or 0) / 1e6,
    }
    loads = sum(v["entitlement_loads"].values())
    cached = v["entitlement_loads"].get("hit", 0) + v["entitlement_loads"].get("negative_hit", 0)
    f = lambda x: "n/a" if x is None else f"{x:.2f}"
    lines = [
        f"RESULT server window={int(length)}s rps={f(v['requests_per_s'])} non_2xx={v['non_2xx']:.0f} "
        + "latency_ms " + " ".join(f"{k}={f(x)}" for k, x in v["server_ms"].items())
        + " service_method_ms " + " ".join(f"{k}={f(x)}" for k, x in v["service_method_ms"].items()),
        f"RESULT server lookups={f(v['entitlement_lookups'])} loads={loads:.0f} "
        f"cache_hit_ratio_per_load={f(cached / loads if loads else None)} loads_by_result={json.dumps({k: round(x) for k, x in v['entitlement_loads'].items()})} "
        f"redis_get_ms p50={f(v['redis_get_ms']['p50'])} p99={f(v['redis_get_ms']['p99'])} "
        f"db_loads={f(v['db_loads'])} db_load_p99_ms={f(v['db_load_p99_ms'])}",
        f"RESULT server hikari active_max={f(v['hikari_active_max'])} pending_max={f(v['hikari_pending_max'])} "
        f"tomcat busy_max={f(v['tomcat_busy_max'])} current_max={f(v['tomcat_current_max'])} "
        f"process_cpu_avg={f(v['process_cpu_avg'])} (share of 4 cores) gc_pause_s_per_s={f(v['gc_pause_s_per_s'])} "
        f"gc_pauses={f(v['gc_pauses'])} alloc_mb_per_s={f(v['alloc_mb_per_s'])}",
    ]
    json.dump({"window": {"start": start, "end": end, "seconds": length}, "values": v, "lines": lines}, sys.stdout, indent=1)


if __name__ == "__main__":
    main()
