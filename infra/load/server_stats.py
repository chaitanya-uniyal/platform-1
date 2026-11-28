#!/usr/bin/env python3
"""Phase 8: server-side numbers and the validity verdict for one k6 run, over the run's MEASURED window only.

Usage: server_stats.py <k6-summary.json> <k6-end-epoch-seconds> <docker-stats.txt>   (called by run.sh)

Window: k6 reports how long the test ran (state.testRunDurationMs), so it started at end - duration. The measured
scenario starts WARMUP later and lasts DURATION (MODE=steady), or is the whole test (MODE=ramp). It is cut at the real
end if the run stopped early. The end time is taken just after `docker compose run` returns, so the window is late by
the container teardown (about 1 s), below the 5 s scrape resolution.

What the numbers are:
- Latency percentiles here are ESTIMATES interpolated inside histogram buckets, whose widths are several percent to a
  few tens of percent of the value. k6's client percentiles are exact and are the numbers of record for before/after
  tables; these show where the time goes. Means (sum / count) are exact.
- Pool and thread usage use Little's law (busy time per second = mean number busy), not gauges sampled every 5 s,
  which miss short bursts. Gauge maxima are printed as "sampled".
- A missing series is reported as n/a, never as 0.

Valid when: k6 said VALID (load delivered, not cut short, checks passed), the app was scraped throughout, the server
received the intended rate (steady: within 1%), and k6 used at most 60% of its cores (the generator was not the limit).
Standard library only. Prints JSON: {window, values, valid, reasons, lines}.
"""
import json
import os
import math
import re
import sys
import urllib.parse
import urllib.request

PROMETHEUS = os.environ.get("PROMETHEUS_URL", "http://localhost:9090")   # another stack: fresh_volume_check.sh
PROJECT = os.environ.get("COMPOSE_PROJECT_NAME", "infra")   # container names are <project>-<service>-1
APP_CONTAINER = f"{PROJECT}-app-1"
EVAL = 'uri="/v1/discounts/evaluate"'
APP_CORES = 1          # infra/docker-compose.yml: app cpuset 0
K6_CORES = 5           # k6 cpuset 5-9
K6_CPU_LIMIT = 0.60    # share of k6's cores above which the generator may be the bottleneck


def seconds(spec):
    m = re.fullmatch(r"(\d+)(s|m)", spec)
    if not m:
        raise SystemExit(f"bad duration {spec!r}")
    return int(m.group(1)) * (60 if m.group(2) == "m" else 1)


def query(expr, at):
    url = PROMETHEUS + "/api/v1/query?" + urllib.parse.urlencode({"query": expr, "time": at})
    with urllib.request.urlopen(url, timeout=10) as res:
        body = json.load(res)
    if body.get("status") != "success":
        raise RuntimeError(f"Prometheus error for {expr}: {body}")
    return body["data"]["result"]


def scalar(expr, at):
    result = query(expr, at)
    if not result:
        return None
    x = float(result[0]["value"][1])
    return None if math.isnan(x) or math.isinf(x) else x


def by_label(expr, at, label):
    return {r["metric"].get(label, ""): float(r["value"][1]) for r in query(expr, at)}


def scaled(x, factor):
    return None if x is None else x * factor


def ratio(a, b):
    return None if a is None or not b else a / b


def container_cpu(stats_file, start, end):
    """Mean CPU (in cores) per container over [start, end] from `docker stats` samples ("123.4%" = 1.234 cores),
    and the largest gap between samples (a gap far above the ~5 s interval means the machine froze or slept)."""
    samples, last_ts, errors = {}, None, 0
    stamps = []
    for line in open(stats_file):
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "SAMPLER_ERROR":
            errors += 1
            continue
        if len(parts) < 3 or not parts[2].endswith("%"):
            continue
        ts = int(parts[0])
        last_ts = ts if last_ts is None else max(last_ts, ts)
        stamps.append(ts)
        if start <= ts <= end:
            name = re.sub(rf"^{re.escape(PROJECT)}-k6-run-.*", "k6", parts[1])
            samples.setdefault(name, []).append(float(parts[2].rstrip("%")) / 100)
    mean = {n: sum(v) / len(v) for n, v in samples.items()}
    count = max((len(v) for v in samples.values()), default=0)
    stamps = sorted(set(t for t in stamps if start - 10 <= t <= end + 10))
    max_gap = max((b - a for a, b in zip(stamps, stamps[1:])), default=None)
    return mean, count, last_ts, errors, max_gap


def main():
    summary = json.load(open(sys.argv[1]))
    k6_end = float(sys.argv[2])
    meta = summary["meta"]
    run_s = summary["state"]["testRunDurationMs"] / 1000
    k6_start = k6_end - run_s
    mode = meta["mode"]
    if mode == "steady":
        start, nominal = k6_start + seconds(meta["warmup"]), seconds(meta["duration"])
    elif mode == "ramp":
        start, nominal = k6_start, run_s
    else:
        raise SystemExit(f"server_stats: no measured window for mode {mode!r}")
    end = min(start + nominal, k6_end)
    length = max(end - start, 1.0)
    w = f"{int(length)}s"
    half = f"{int(length / 2)}s"

    def q(p, metric, sel=""):
        s = f"{{{sel}}}" if sel else ""
        return scalar(f"histogram_quantile({p}, sum by (le) (increase({metric}_bucket{s}[{w}])))", end)

    def mean_ms(metric, sel=""):
        s = f"{{{sel}}}" if sel else ""
        return scaled(ratio(scalar(f"sum(increase({metric}_sum{s}[{w}]))", end),
                            scalar(f"sum(increase({metric}_count{s}[{w}]))", end)), 1000)

    loads = by_label(f"sum by (result) (increase(entitlement_cache_total[{w}]))", end, "result")
    first = by_label(f"sum by (result) (increase(entitlement_cache_total[{half}]))", end - length / 2, "result")
    second = by_label(f"sum by (result) (increase(entitlement_cache_total[{half}]))", end, "result")

    # one of these four per load; write_error / evict_error are extra events, not loads (Phase 8 review)
    load_results = ("hit", "negative_hit", "miss", "error")
    loads = {r: n for r, n in loads.items() if r in load_results}
    first = {r: n for r, n in first.items() if r in load_results}
    second = {r: n for r, n in second.items() if r in load_results}

    def miss_ratio(d):
        total = sum(d.values())
        return None if not total else (d.get("miss", 0) + d.get("error", 0)) / total

    v = {
        "scraped_throughout": scalar(f'min_over_time(up{{job="discount-service"}}[{w}])', end) == 1,
        "requests_per_s": ratio(scalar(f"sum(increase(http_server_requests_seconds_count{{{EVAL}}}[{w}]))", end), length),
        # no non-2xx series at all means none happened (the request series itself is checked separately)
        "non_2xx": scalar(f'sum(increase(http_server_requests_seconds_count{{{EVAL},outcome!="SUCCESS"}}[{w}])) or vector(0)', end),
        "server_ms_estimate": {f"p{p * 100:g}": scaled(q(p, "http_server_requests_seconds", EVAL), 1000)
                               for p in (0.5, 0.95, 0.99, 0.999)},
        "server_mean_ms": mean_ms("http_server_requests_seconds", EVAL),
        "service_method_mean_ms": mean_ms("discount_evaluate_seconds", 'path="precomputed"'),
        "service_method_p99_ms_estimate": scaled(q(0.99, "discount_evaluate_seconds", 'path="precomputed"'), 1000),
        "inflight_mean": ratio(scalar(f"sum(increase(http_server_requests_seconds_sum{{{EVAL}}}[{w}]))", end), length),
        "entitlement_lookups": scalar(f"increase(entitlement_lookups_total[{w}])", end),
        "entitlement_loads": loads,
        "miss_ratio": miss_ratio(loads),
        "miss_ratio_first_half": miss_ratio(first),
        "miss_ratio_second_half": miss_ratio(second),
        "redis_get_mean_ms": mean_ms("lettuce_command_completion_seconds", 'command="GET"'),
        "redis_get_p99_ms_estimate": scaled(q(0.99, "lettuce_command_completion_seconds", 'command="GET"'), 1000),
        "db_loads": scalar(f"sum(increase(entitlement_db_load_seconds_count[{w}]))", end),
        "db_load_mean_ms": mean_ms("entitlement_db_load_seconds"),
        "db_load_p99_ms_estimate": scaled(q(0.99, "entitlement_db_load_seconds"), 1000),
        "hikari_busy_mean": ratio(scalar(f"sum(increase(hikaricp_connections_usage_seconds_sum[{w}]))", end), length),
        "hikari_acquire_mean_ms": mean_ms("hikaricp_connections_acquire_seconds"),
        "hikari_acquire_max_ms_decaying": scaled(scalar(f"max_over_time(hikaricp_connections_acquire_seconds_max[{w}])", end), 1000),
        "hikari_timeouts": scalar(f"sum(increase(hikaricp_connections_timeout_total[{w}]))", end),
        "hikari_pending_max_sampled": scalar(f"max_over_time(hikaricp_connections_pending[{w}])", end),
        "tomcat_busy_max_sampled": scalar(f"max_over_time(tomcat_threads_busy_threads[{w}])", end),
        "tomcat_current_max_sampled": scalar(f"max_over_time(tomcat_threads_current_threads[{w}])", end),
        "process_cpu_share_of_app_cores": scalar(f"avg_over_time(process_cpu_usage[{w}])", end),
        "gc_pause_s_per_s": ratio(scalar(f"sum(increase(jvm_gc_pause_seconds_sum[{w}]))", end), length),
        "gc_pauses": scalar(f"sum(increase(jvm_gc_pause_seconds_count[{w}]))", end),
        "alloc_mb_per_s": scaled(ratio(scalar(f"sum(increase(jvm_gc_memory_allocated_bytes_total[{w}]))", end), length), 1e-6),
    }
    cpu, samples, last_sample, sampler_errors, max_gap = container_cpu(sys.argv[3], start, end)
    v["docker_stats_max_gap_s"] = max_gap
    v["container_cpu_cores_mean"] = cpu
    v["docker_stats_samples_in_window"] = samples
    rps = v["requests_per_s"]
    v["app_cpu_ms_per_request"] = scaled(ratio(cpu.get(APP_CONTAINER), rps), 1000)
    v["k6_cpu_ms_per_request"] = scaled(ratio(cpu.get("k6"), rps), 1000)

    reasons = []
    if not meta.get("valid", False):
        reasons.append("k6: " + "; ".join(meta.get("reasons") or ["not valid"]))
    if not v["scraped_throughout"]:
        reasons.append("the app was not scraped throughout the window")
    if rps is None:
        reasons.append("no server request count")
    elif mode == "steady" and abs(rps - meta["rate"]) / meta["rate"] > 0.01:
        reasons.append(f"server received {rps:.1f}/s, not the intended {meta['rate']}/s")
    k6_cpu = cpu.get("k6")
    if k6_cpu is None or samples < 3:
        reasons.append("too few docker stats samples to check the generator's CPU")
    elif k6_cpu > K6_CPU_LIMIT * K6_CORES:
        reasons.append(f"k6 used {k6_cpu:.2f} of its {K6_CORES} cores: the generator may be the limit")
    if max_gap is not None and max_gap > 20:
        reasons.append(f"a {max_gap} s gap between docker stats samples (the machine froze or slept)")
    if last_sample is None or last_sample < end - 10:
        reasons.append("the docker stats sampler stopped before the end of the window")
    valid = not reasons

    f = lambda x: "n/a" if x is None else f"{x:.2f}"
    m = lambda x: "n/a" if x is None else f"{x:.3f}"
    lines = [
        f"RESULT server window={length:.0f}s rps={f(rps)} non_2xx={f(v['non_2xx'])} mean_ms={m(v['server_mean_ms'])} "
        + "estimate_ms " + " ".join(f"{k}={f(x)}" for k, x in v["server_ms_estimate"].items())
        + f" | service method mean_ms={m(v['service_method_mean_ms'])} p99_estimate={f(v['service_method_p99_ms_estimate'])}"
        + f" | in flight (mean)={f(v['inflight_mean'])}",
        f"RESULT cache lookups={f(v['entitlement_lookups'])} loads={json.dumps({k: round(x) for k, x in loads.items()})} "
        f"miss_ratio={m(v['miss_ratio'])} (halves {m(v['miss_ratio_first_half'])} / {m(v['miss_ratio_second_half'])}) "
        f"redis GET mean_ms={m(v['redis_get_mean_ms'])} p99_estimate={f(v['redis_get_p99_ms_estimate'])} "
        f"db loads={f(v['db_loads'])} mean_ms={m(v['db_load_mean_ms'])} p99_estimate={f(v['db_load_p99_ms_estimate'])}",
        f"RESULT pool busy_mean={m(v['hikari_busy_mean'])} of 10 acquire mean_ms={m(v['hikari_acquire_mean_ms'])} "
        f"max_ms(decaying)={f(v['hikari_acquire_max_ms_decaying'])} timeouts={f(v['hikari_timeouts'])} "
        f"pending_max(sampled)={f(v['hikari_pending_max_sampled'])} | tomcat busy_max(sampled)={f(v['tomcat_busy_max_sampled'])} "
        f"current_max(sampled)={f(v['tomcat_current_max_sampled'])}",
        f"RESULT jvm process_cpu={f(v['process_cpu_share_of_app_cores'])} of {APP_CORES} cores gc_pause_s/s={m(v['gc_pause_s_per_s'])} "
        f"gc_pauses={f(v['gc_pauses'])} alloc_MB/s={f(v['alloc_mb_per_s'])}",
        "RESULT cpu cores (docker stats mean, " + str(samples) + " samples) "
        + " ".join(f"{n.replace('infra-', '').replace('-1', '')}={x:.2f}" for n, x in sorted(cpu.items()))
        + f" | app ms/request={f(v['app_cpu_ms_per_request'])} k6 ms/request={f(v['k6_cpu_ms_per_request'])}"
        + (f" sampler_errors={sampler_errors}" if sampler_errors else ""),
        f"RESULT run validity={'VALID' if valid else 'INVALID reason=' + ' | '.join(reasons)}",
    ]
    json.dump({"window": {"start": start, "end": end, "seconds": length}, "values": v, "valid": valid,
               "reasons": reasons, "lines": lines}, sys.stdout, indent=1)


if __name__ == "__main__":
    main()
