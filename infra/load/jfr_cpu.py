#!/usr/bin/env python3
"""Initiative 1 audit, tail stalls: where did the app's CPU go, second by second, during a run?

Usage: jfr_cpu.py <results-dir> <run> [<bin seconds, default 5>]
  reads <run>.jfr (run.sh keeps it when APP_JAVA_OPTS started a recording with jdk.ThreadCPULoad#period=1s and
  jdk.Compilation#threshold=0ms), <run>-server.json (the measured window) and, from Prometheus, the slow requests per
  scrape (as stall_timeline.py). Needs the JDK's `jfr` tool (JAVA_HOME or /usr/libexec/java_home -v 21).

Per bin, as a share of the app's one core:
  jvm      the whole JVM (jdk.CPULoad jvmUser + jvmSystem, which JFR normalises by ALL the machine's CPUs, here
           rescaled to the app's one core with jdk.CPUInformation.hwThreads; a first version did not, and showed 0.07)
  request  Tomcat request threads (http-nio-*-exec-*), from jdk.ThreadCPULoad; req sys = their kernel-mode part
  jit      C1 and C2 compiler threads
  io       Lettuce and Kafka client threads
  other    every other Java thread
  native   jvm minus all Java threads: mostly GC workers, which are not Java threads and so have no ThreadCPULoad
plus compile ms (sum of jdk.Compilation durations that ended in the bin), GC pause ms (jdk.GarbageCollection
sumOfPauses) and the slow requests (> 50 ms) the server counted. Then the means of calm bins vs stalled bins.
Standard library only.
"""
import json
import os
import subprocess
import sys
from datetime import datetime

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from stall_timeline import STEP, URI, bucket_bound, le_label, series  # noqa: E402


def jfr_tool():
    home = os.environ.get("JAVA_HOME") or subprocess.run(
        ["/usr/libexec/java_home", "-v", "21"], capture_output=True, text=True, check=True).stdout.strip()
    return os.path.join(home, "bin", "jfr")


def events(path, names):
    out = subprocess.run([jfr_tool(), "print", "--json", "--events", ",".join(names), path],
                         capture_output=True, text=True, check=True).stdout
    return json.loads(out)["recording"]["events"]


def ts(iso):
    whole, _, frac = iso.rstrip("Z").partition(".")
    return datetime.strptime(whole + "+0000", "%Y-%m-%dT%H:%M:%S%z").timestamp() + float("0." + (frac or "0"))


def millis(duration):
    """JFR JSON durations look like "PT0.012345S" (or with M for minutes)."""
    d = duration[2:]
    minutes = 0.0
    if "M" in d:
        m, d = d.split("M")
        minutes = float(m)
    return (minutes * 60 + float(d.rstrip("S") or 0)) * 1000


def group(name):
    if "-exec-" in name and name.startswith("http-nio"):
        return "request"
    if "CompilerThread" in name:
        return "jit"
    if name.startswith("lettuce") or "kafka" in name.lower() or "KafkaListener" in name:
        return "io"
    return "other"


def main():
    results, run = sys.argv[1], sys.argv[2]
    width = int(sys.argv[3]) if len(sys.argv) > 3 else STEP
    window = json.load(open(os.path.join(results, run + "-server.json")))["window"]
    start, end = window["start"], window["end"]
    ev = events(os.path.join(results, run + ".jfr"),
                ["jdk.ThreadCPULoad", "jdk.CPULoad", "jdk.Compilation", "jdk.GarbageCollection", "jdk.CPUInformation"])
    hw = next((e["values"]["hwThreads"] for e in ev if e["type"] == "jdk.CPUInformation"), 1)
    keys = ["jvm", "request", "jit", "io", "other", "req_sys"]
    bins = {}

    def b(t):
        return bins.setdefault(int((t - start) // width), {k: 0.0 for k in keys + ["compile_ms", "gc_ms", "n"]})

    seconds = {}   # per-second sums, so one 1 s sample counts once per second
    for e in ev:
        v, kind = e["values"], e["type"]
        t = ts(v["startTime"])
        if not start <= t < end:
            continue
        if kind == "jdk.ThreadCPULoad":
            name = (v.get("eventThread") or {}).get("javaName") or "?"
            s = seconds.setdefault(int(t), {k: 0.0 for k in keys})
            s[group(name)] += v["user"] + v["system"]
            if group(name) == "request":
                s["req_sys"] += v["system"]
        elif kind == "jdk.CPULoad":
            seconds.setdefault(int(t), {k: 0.0 for k in keys})["jvm"] += (v["jvmUser"] + v["jvmSystem"]) * hw
        elif kind == "jdk.Compilation":
            b(t + millis(v["duration"]) / 1000)["compile_ms"] += millis(v["duration"])
        elif kind == "jdk.GarbageCollection":
            b(t)["gc_ms"] += millis(v["sumOfPauses"])
    for sec, s in seconds.items():
        x = b(sec)
        for k in keys:
            x[k] += s[k]
        x["n"] += 1
    le = bucket_bound(0.05)
    total = series(f"sum(http_server_requests_seconds_count{{{URI}}})", start - STEP, end + STEP)
    fast = series(f'sum(http_server_requests_seconds_bucket{{{URI},le="{le_label(le)}"}})', start - STEP, end + STEP)
    ts_ = sorted(t for t in total if t in fast)
    slow_by_bin = {}
    for p, t in zip(ts_, ts_[1:]):
        n = (total[t] - fast[t]) - (total[p] - fast[p])
        i = int((t - STEP - start) // width)   # a scrape at t counts requests that finished in (t - STEP, t]
        slow_by_bin[i] = slow_by_bin.get(i, 0) + max(n, 0)
    print(f"run {run}: share of the app's core per {width} s bin (means of 1 s samples; JVM total rescaled by "
          f"{hw} hardware threads); slow = server requests > 50 ms")
    print(f"{'bin':>9} {'jvm':>5} {'request':>7} {'req sys':>7} {'jit':>5} {'io':>5} {'other':>5} {'native':>6} "
          f"{'compile ms':>10} {'GC pause ms':>11} {'slow':>6}")
    rows = []
    for i in sorted(bins):
        x = bins[i]
        n = max(x["n"], 1)
        r = {k: x[k] / n for k in keys}
        r["native"] = max(r["jvm"] - sum(r[k] for k in ("request", "jit", "io", "other")), 0.0)
        r.update(compile_ms=x["compile_ms"], gc_ms=x["gc_ms"], slow=slow_by_bin.get(i, 0), i=i)
        rows.append(r)
        at = datetime.fromtimestamp(start + i * width).strftime("%H:%M:%S")
        print(f"{at:>9} {r['jvm']:5.2f} {r['request']:7.2f} {r['req_sys']:7.2f} {r['jit']:5.2f} {r['io']:5.2f} {r['other']:5.2f} "
              f"{r['native']:6.2f} {r['compile_ms']:10.0f} {r['gc_ms']:11.0f} {r['slow']:6.0f}")
    calm = [r for r in rows if r["slow"] == 0]
    stalled = [r for r in rows if r["slow"] >= 50]
    for label, rs in (("calm (0 slow)", calm), ("stalled (>= 50 slow)", stalled)):
        if rs:
            m = {k: sum(r[k] for r in rs) / len(rs) for k in ["jvm", "request", "req_sys", "jit", "io", "other",
                                                             "native", "compile_ms", "gc_ms"]}
            print(f"{label:>22}: {len(rs)} bins  jvm {m['jvm']:.2f}  request {m['request']:.2f} (sys {m['req_sys']:.2f})  "
                  f"jit {m['jit']:.2f}  "
                  f"io {m['io']:.2f}  other {m['other']:.2f}  native {m['native']:.2f}  "
                  f"compile {m['compile_ms']:.0f} ms  GC pause {m['gc_ms']:.0f} ms per bin")


if __name__ == "__main__":
    main()
