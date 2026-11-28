#!/usr/bin/env python3
"""Phase 8 diagnostic: line up, per Prometheus scrape (5 s), the app's slow requests and Tomcat threads with the
StallProbe gaps on each core and the JVM's long safepoints, from the start of the pre-warm to the end of the measured
window of one run.

Usage: stall_timeline.py <results-dir> <run> [<threshold ms>]
  reads <run>-server.json (window), <run>-prewarm.json (start), probe-<core>-*.txt (probe.sh collect; only files
  whose SPAN covers the run), <run>-jvm.log
  (-Xlog:safepoint,gc with the time decoration) when present, and queries Prometheus on localhost:9090.

When the probes printed WORK lines, a per-scrape table follows: slow requests, Tomcat threads, the app's CPU % and
the probe's thread CPU time for its fixed work on each core (a higher number = a slower core).
Slow requests per scrape come from the histogram buckets (count above the smallest bucket bound >= the threshold,
default 100 ms), as the difference between consecutive scrapes. Not from http_server_requests_seconds_max: Micrometer's
max decays over about 2 minutes, so one slow request shows up in every scrape for that long.
Standard library only.
"""
import glob
import json
import os
import re
import sys
import urllib.parse
import urllib.request
from datetime import datetime

PROMETHEUS = os.environ.get("PROMETHEUS_URL", "http://localhost:9090")   # another stack: fresh_volume_check.sh
PROJECT = os.environ.get("COMPOSE_PROJECT_NAME", "infra")   # container names are <project>-<service>-1
APP_CONTAINER = f"{PROJECT}-app-1"
STEP = 5
URI = 'uri="/v1/discounts/evaluate"'


def series(expr, start, end):
    url = f"{PROMETHEUS}/api/v1/query_range?" + urllib.parse.urlencode(
        {"query": expr, "start": start, "end": end, "step": STEP})
    with urllib.request.urlopen(url, timeout=10) as res:
        data = json.load(res)["data"]["result"]
    return {float(t): float(v) for t, v in data[0]["values"]} if data else {}


def bucket_bound(threshold_s):
    url = f"{PROMETHEUS}/api/v1/series?" + urllib.parse.urlencode(
        {"match[]": f"http_server_requests_seconds_bucket{{{URI}}}"})
    with urllib.request.urlopen(url, timeout=10) as res:
        les = sorted({float(s["le"]) for s in json.load(res)["data"] if s["le"] != "+Inf"})
    above = [le for le in les if le >= threshold_s]
    return above[0] if above else les[-1]


def le_label(le):
    return repr(le) if le != int(le) else f"{le:.1f}"


def probe_files(results):
    """Every probe file (probe-<core>-<start>.txt from probe.sh collect, or a transcribed one): core -> list of
    (span start s, span end s, [(gap at s, late ms)], [(work at s, cpu us)]). The span comes from the SPAN line;
    a file without one gets it from its first and last TICK/WORK line (a TICK closes the 10 s before it)."""
    files = {}
    for path in sorted(glob.glob(os.path.join(results, "probe-*.txt"))):
        core = os.path.basename(path)[len("probe-"):-len(".txt")].split("-")[0]
        span, gaps, work, marks = None, [], [], []
        for f in (line.split() for line in open(path)):
            if not f:
                continue
            if f[0] == "SPAN":
                span = (int(f[1]) / 1000.0, int(f[2]) / 1000.0)
            elif f[0] == "GAP":
                gaps.append((int(f[1]) / 1000.0, int(f[2])))
            elif f[0] == "WORK":
                work.append((int(f[1]) / 1000.0, int(f[2])))
                marks.append(int(f[1]) / 1000.0)
            elif f[0] == "TICK":
                marks.append(int(f[1]) / 1000.0 - 10)
                marks.append(int(f[1]) / 1000.0)
        if span is None and marks:
            span = (min(marks), max(marks))
        if span:
            files.setdefault(core, []).append((span[0], span[1], gaps, work))
    return files


def covering(files, start, end):
    """Per core, the gaps and work samples of the files whose span covers [start, end]; cores with none are left
    out, so a window no probe watched reads as "no probe data", never as "0 gaps"."""
    out = {}
    for core, fs in files.items():
        cover = [f for f in fs if f[0] <= start and f[1] >= end]
        if cover:
            out[core] = ([g for f in cover for g in f[2]], [w for f in cover for w in f[3]])
    return out


def app_cpu_samples(results, run):
    path = os.path.join(results, run + "-docker-stats.txt")
    out = []
    if os.path.exists(path):
        for line in open(path):
            f = line.split()
            if len(f) > 2 and f[1] == APP_CONTAINER and f[2].endswith("%"):
                out.append((int(f[0]), float(f[2][:-1])))
    return out


def speed_table(results, run, start, end, slow, threads, probes):
    """Per scrape in the window: slow requests, Tomcat threads, the app's CPU % (nearest docker stats sample) and
    the median CPU time of the probe's fixed work on each core in that 5 s (higher = slower core)."""
    work = {core: w for core, (_, w) in probes.items() if w}
    if not work:
        return
    cpu = app_cpu_samples(results, run)
    cores = sorted(work)
    print(f"\n{'scrape':>8} {'slow':>6} {'threads':>7} {'app CPU%':>8} " + " ".join(f"{'work us c' + c:>11}" for c in cores))
    for t in sorted(threads):
        if not start <= t <= end + STEP:
            continue
        near = min(cpu, key=lambda s: abs(s[0] - t), default=None)
        cols = []
        for c in cores:
            xs = sorted(us for at, us in work[c] if t - STEP < at <= t)
            cols.append(f"{xs[len(xs) // 2]:11d}" if xs else f"{'-':>11}")
        print(f"{datetime.fromtimestamp(t):%H:%M:%S} {slow.get(t, 0):6.0f} {threads[t]:7.0f} "
              f"{near[1] if near and abs(near[0] - t) <= 5 else float('nan'):8.1f} " + " ".join(cols))


def safepoints(path, threshold_ms=20.0):
    """-Xlog:safepoint lines: '[<iso time>][<uptime>s][info][safepoint] Safepoint "X", ... Reaching safepoint: N ns,
    ... Total: N ns'. Returns (epoch s, name, total ms, time to reach ms)."""
    out = []
    if not os.path.exists(path):
        return out
    pat = re.compile(r'^\[([^\]]+)\].*Safepoint "([^"]+)".*Reaching safepoint: (\d+) ns.*Total: (\d+) ns')
    for line in open(path):
        m = pat.search(line)
        if m and int(m.group(4)) / 1e6 >= threshold_ms:
            at = datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp()
            out.append((at, m.group(2), int(m.group(4)) / 1e6, int(m.group(3)) / 1e6))
    return out


def main():
    results, run = sys.argv[1], sys.argv[2]
    threshold_ms = float(sys.argv[3]) if len(sys.argv) > 3 else 100.0
    window = json.load(open(os.path.join(results, run + "-server.json")))["window"]
    w_start, end = window["start"], window["end"]
    start = w_start
    prewarm = os.path.join(results, run + "-prewarm.json")
    if os.path.exists(prewarm):
        start = datetime.strptime(json.load(open(prewarm))["meta"]["started"], "%Y-%m-%dT%H:%M:%S%z").timestamp()
    le = bucket_bound(threshold_ms / 1000)
    total = series(f'sum(http_server_requests_seconds_count{{{URI}}})', start - STEP, end + STEP)
    fast = series(f'sum(http_server_requests_seconds_bucket{{{URI},le="{le_label(le)}"}})', start - STEP, end + STEP)
    threads = series("max(tomcat_threads_current_threads)", start - STEP, end + STEP)
    ts = sorted(t for t in total if t in fast)
    slow = {}   # scrape time -> requests slower than `le` that finished since the previous scrape
    for prev, t in zip(ts, ts[1:]):
        n = (total[t] - fast[t]) - (total[prev] - fast[prev])
        if n > 0:
            slow[t] = n
    files = probe_files(results)
    probes = covering(files, start, end)   # only probes that ran for the whole run
    gaps = {core: g for core, (g, _) in probes.items()}
    sps = safepoints(os.path.join(results, run + "-jvm.log"))
    events = [(t, f"scrape    {n:6.0f} requests > {le * 1000:.0f} ms   tomcat threads {threads.get(t, float('nan')):.0f}")
              for t, n in slow.items()]
    events += [(t, f"probe     core {core} late {late} ms") for core, gs in gaps.items() for t, late in gs
               if start - STEP <= t <= end + STEP]
    events += [(t, f"safepoint {name} total {tot:.1f} ms (reaching {reach:.1f} ms)") for t, name, tot, reach in sps
               if start - STEP <= t <= end + STEP]
    for t, text in sorted(events):
        mark = "W" if t >= w_start else "p"   # W = in the measured window, p = pre-warm or warm-up
        print(f"{datetime.fromtimestamp(t).strftime('%H:%M:%S.%f')[:-3]} {mark}  {text}")
    in_window = {t: n for t, n in slow.items() if w_start < t <= end + STEP}
    # from the pre-warm on only: the samples just before it can still be the previous run's container
    threads = {t: v for t, v in threads.items() if start <= t <= end + STEP}
    print(f"\nfrom {datetime.fromtimestamp(start):%H:%M:%S} (pre-warm) to {datetime.fromtimestamp(end):%H:%M:%S}, "
          f"window from {datetime.fromtimestamp(w_start):%H:%M:%S}: {len(slow)} scrapes with requests over "
          f"{le * 1000:.0f} ms ({len(in_window)} in the window, {sum(in_window.values()):.0f} requests); "
          f"max tomcat threads {max(threads.values(), default=float('nan')):.0f}")
    for core in sorted(set(files) - set(probes)):
        print(f"probe core {core}: no probe data for this window (no probe file spans it)")
    if not files:
        print("probe: no probe files")
    for core, gs in gaps.items():
        near = sum(1 for t in slow if any(t - STEP - 1 <= g <= t + 1 for g, _ in gs))
        span = [late for g, late in gs if start <= g <= end]
        print(f"probe core {core}: {len(span)} gaps over 20 ms (max {max(span, default=0)} ms); "
              f"{near} of {len(slow)} slow scrapes had one in the same 5 s")
    print(f"safepoints >= 20 ms: {sum(1 for t, *_ in sps if start <= t <= end)}")
    speed_table(results, run, w_start, end, slow, threads, probes)


if __name__ == "__main__":
    main()
