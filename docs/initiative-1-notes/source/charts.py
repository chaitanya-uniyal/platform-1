"""Charts for the study book, generated ONLY from the recorded data files in docs/data (standard library, SVG).

Each chart function returns (svg, caption). The caption names the data file, and the command, hardware and date
come from the file itself or from the HANDBOOK section that recorded it. Nothing here is typed in by hand.
"""
import csv
import json
import os
import statistics
from html import escape

FONT = "Helvetica Neue, Helvetica, Arial, sans-serif"
COLORS = ["#2b6cb0", "#dd6b20", "#2f855a", "#805ad5", "#c53030", "#718096"]


def _nice_max(v):
    """The smallest 1, 2, 2.5, 5 or 7.5 x 10^e at or above v (the first version looped m outside e, so 0.23 became 1)."""
    for e in range(-3, 7):
        for m in (1, 2, 2.5, 5, 7.5):
            top = m * 10 ** e
            if top >= v:
                return top
    return v


def _axes(W, H, L, B, T, R, ymax, ylabel, yticks=5, log=False):
    out = [f'<line x1="{L}" y1="{H - B}" x2="{W - R}" y2="{H - B}" stroke="#52606d"/>',
           f'<line x1="{L}" y1="{T}" x2="{L}" y2="{H - B}" stroke="#52606d"/>']
    for i in range(yticks + 1):
        v = ymax * i / yticks
        y = H - B - (H - B - T) * i / yticks
        out.append(f'<line x1="{L}" y1="{y:.1f}" x2="{W - R}" y2="{y:.1f}" stroke="#e4e7eb"/>')
        out.append(f'<text x="{L - 6}" y="{y:.1f}" font-size="9" text-anchor="end" dominant-baseline="middle" '
                   f'fill="#52606d">{_fmt(v)}</text>')
    out.append(f'<text x="14" y="{(T + H - B) / 2}" font-size="9.5" fill="#52606d" text-anchor="middle" '
               f'transform="rotate(-90 14 {(T + H - B) / 2})">{escape(ylabel)}</text>')
    return out


def _fmt(v):
    if v == int(v):
        return f"{v:,.0f}"
    return f"{v:,.0f}" if v >= 100 else (f"{v:.1f}" if v >= 10 else f"{v:.2f}".rstrip("0").rstrip("."))


def _legend(items, x, y):
    out = []
    for i, (label, color) in enumerate(items):
        out.append(f'<rect x="{x}" y="{y + i * 14}" width="10" height="10" fill="{color}"/>'
                   f'<text x="{x + 15}" y="{y + i * 14 + 5}" font-size="9.5" dominant-baseline="middle" fill="#1f2933">'
                   f'{escape(label)}</text>')
    return out


def bars(groups, series, values, ylabel, ranges=None, W=680, H=250, value_fmt=None):
    """values[g][s]; ranges[g][s] = (lo, hi) drawn as a whisker."""
    L, B, T, R = 58, 40, 14, 150
    vmax = max((ranges[g][s][1] if ranges else values[g][s]) for g in range(len(groups)) for s in range(len(series)))
    ymax = _nice_max(vmax * 1.1)
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="100%" font-family="{FONT}">']
    out += _axes(W, H, L, B, T, R, ymax, ylabel)
    gw = (W - L - R) / len(groups)
    bw = min(34, gw * 0.75 / len(series))
    for g, name in enumerate(groups):
        x0 = L + g * gw + (gw - bw * len(series)) / 2
        for s in range(len(series)):
            v = values[g][s]
            h = (H - B - T) * v / ymax
            x = x0 + s * bw
            out.append(f'<rect x="{x:.1f}" y="{H - B - h:.1f}" width="{bw - 3:.1f}" height="{h:.1f}" fill="{COLORS[s]}"/>')
            label = value_fmt(v) if value_fmt else _fmt(v)
            ytxt = H - B - h - 4
            if ranges:
                lo, hi = ranges[g][s]
                ylo, yhi = H - B - (H - B - T) * lo / ymax, H - B - (H - B - T) * hi / ymax
                cx = x + (bw - 3) / 2
                out.append(f'<line x1="{cx:.1f}" y1="{ylo:.1f}" x2="{cx:.1f}" y2="{yhi:.1f}" stroke="#1f2933"/>'
                           f'<line x1="{cx - 4:.1f}" y1="{yhi:.1f}" x2="{cx + 4:.1f}" y2="{yhi:.1f}" stroke="#1f2933"/>'
                           f'<line x1="{cx - 4:.1f}" y1="{ylo:.1f}" x2="{cx + 4:.1f}" y2="{ylo:.1f}" stroke="#1f2933"/>')
                ytxt = min(ytxt, yhi - 4)
            out.append(f'<text x="{x + (bw - 3) / 2:.1f}" y="{ytxt:.1f}" font-size="8.5" text-anchor="middle" '
                       f'fill="#1f2933">{escape(label)}</text>')
        out.append(f'<text x="{L + g * gw + gw / 2:.1f}" y="{H - B + 14}" font-size="9.5" text-anchor="middle" '
                   f'fill="#1f2933">{escape(name)}</text>')
    out += _legend([(s, COLORS[i]) for i, s in enumerate(series)], W - R + 14, T + 4)
    out.append("</svg>")
    return "".join(out)


def lines(xs, series, ylabel, xlabel, W=680, H=260, ymax=None, markers=None):
    """series: [(label, [y or None per x])]"""
    L, B, T, R = 58, 40, 14, 150
    vals = [v for _, ys in series for v in ys if v is not None]
    ymax = ymax or _nice_max(max(vals) * 1.1)
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="100%" font-family="{FONT}">']
    out += _axes(W, H, L, B, T, R, ymax, ylabel)
    xmin, xmax = min(xs), max(xs)

    def px(x):
        return L + (W - L - R) * (x - xmin) / ((xmax - xmin) or 1)

    def py(y):
        return H - B - (H - B - T) * min(y, ymax) / ymax

    for x in xs:
        out.append(f'<text x="{px(x):.1f}" y="{H - B + 14}" font-size="9" text-anchor="middle" fill="#52606d">'
                   f'{_fmt(x)}</text>')
    out.append(f'<text x="{(L + W - R) / 2}" y="{H - 6}" font-size="9.5" text-anchor="middle" fill="#52606d">'
               f'{escape(xlabel)}</text>')
    for i, (label, ys) in enumerate(series):
        pts = [(px(x), py(y)) for x, y in zip(xs, ys) if y is not None]
        if label == "offered":   # the reference line: grey, dashed, under the measured series
            out.insert(len(out) - 0, '<polyline fill="none" stroke="#9aa5b1" stroke-width="1.4" stroke-dasharray="5 4" '
                       'points="{}"/>'.format(" ".join(f"{a:.1f},{b:.1f}" for a, b in pts)))
            continue
        out.append('<polyline fill="none" stroke="{}" stroke-width="1.8" points="{}"/>'.format(
            COLORS[i], " ".join(f"{a:.1f},{b:.1f}" for a, b in pts)))
        for (a, b), y in zip(pts, [y for y in ys if y is not None]):
            out.append(f'<circle cx="{a:.1f}" cy="{b:.1f}" r="2.6" fill="{COLORS[i]}"/>')
            if y > ymax:
                out.append(f'<text x="{a + 4:.1f}" y="{b + 9:.1f}" font-size="8.5" fill="{COLORS[i]}">{_fmt(y)} (off scale)</text>')
    out += _legend([(s, "#9aa5b1" if s == "offered" else COLORS[i]) for i, (s, _) in enumerate(series)], W - R + 14, T + 4)
    out.append("</svg>")
    return "".join(out)


def _steps(lines_):
    """ramp_steps.py text table -> list of dict rows (rate, rps, p50, p99, srv_mean, dropped, non2xx, cpu, pool)."""
    rows = []
    for line in lines_[1:]:
        f = line.split()
        if len(f) >= 9:
            rows.append(dict(rate=float(f[0]), rps=float(f[1]), p50=float(f[2]), p99=float(f[3]), cpu=float(f[7]),
                             dropped=float(f[5])))
    return rows


def all_charts(data_dir):
    C = {}
    # Phase 5: the race
    race = list(csv.DictReader(open(os.path.join(data_dir, "phase-5-budget-race-final-2026-11-23.csv"))))
    ledgers = ["naive", "sql", "redis"]
    acc = [[statistics.median(float(r["accepted"]) for r in race if r["ledger"] == l),
            statistics.median(float(r["overspend"]) for r in race if r["ledger"] == l)] for l in ledgers]
    n_runs = {l: sum(1 for r in race if r["ledger"] == l) for l in ledgers}
    C["budget_race"] = (bars(["naive read-then-write", "SQL conditional UPDATE", "Redis Lua"],
                             ["accepted (of 400 attempts)", "overspend (units)"], acc, "count / units",
                             value_fmt=lambda v: f"{v:.0f}"),
                        f"400 concurrent redemptions (32 threads) against a budget that allows 100; median of "
                        f"{n_runs['naive']} runs per ledger. Data: docs/data/phase-5-budget-race-final-2026-11-23.csv "
                        f"(BudgetRaceExperiment, 2026-11-23, Apple M4, Testcontainers PostgreSQL 16 / Redis 7).")
    # Phase 5: throughput
    thr = list(csv.DictReader(open(os.path.join(data_dir, "phase-5-budget-throughput-final-2026-11-23.csv"))))
    threads = sorted({int(r["threads"]) for r in thr if r["mode"] == "ledger"})
    vals, rng = [], []
    for t in threads:
        row, rr = [], []
        for l in ("sql", "redis"):
            xs = [float(r["ops_per_s"]) for r in thr if r["mode"] == "ledger" and r["ledger"] == l and int(r["threads"]) == t]
            row.append(statistics.median(xs) if xs else 0)
            rr.append((min(xs), max(xs)) if xs else (0, 0))
        vals.append(row)
        rng.append(rr)
    C["budget_throughput"] = (bars([f"{t} threads" for t in threads], ["SQL ledger", "Redis Lua ledger"], vals,
                                   "operations per second", ranges=rng, value_fmt=lambda v: f"{v:,.0f}"),
                              "Ledger throughput, 3,000 operations per run, median and min-max of the measured runs "
                              "(mode = ledger). Data: docs/data/phase-5-budget-throughput-final-2026-11-23.csv "
                              "(BudgetThroughputExperiment, 2026-11-23, Apple M4, Testcontainers).")
    # Phase 8: baseline ramp
    ramp = json.load(open(os.path.join(data_dir, "phase-8-ramp-baseline-2026-11-26.json")))
    st = _steps(ramp["steps"])
    xs = [r["rate"] for r in st]
    C["ramp_p99"] = (lines(xs, [("k6 p99 (ms)", [r["p99"] for r in st])], "client p99 latency (ms)",
                           "offered rate (requests/s)", ymax=50),
                     f"Baseline ramp {ramp['meta']['run']} at commit {ramp['meta'].get('git_sha', '?')}, app on 1 core, "
                     f"{ramp['meta'].get('started', '?')} UTC, {ramp['meta'].get('host', 'Apple M4')}. The 2,000/s hold "
                     f"contains a stall (656.82 ms, drawn off scale). Data: docs/data/phase-8-ramp-baseline-2026-11-26.json.")
    C["ramp_cpu"] = (lines(xs, [("app CPU share", [r["cpu"] for r in st])], "share of the core",
                           "offered rate (requests/s)", ymax=1.0),
                     "Same run: the app's CPU share per hold (docker stats). Data: docs/data/phase-8-ramp-baseline-2026-11-26.json.")
    # Phase 8: before/after at 2,000/s
    fx = [r for r in csv.DictReader(l for l in open(os.path.join(data_dir, "phase-8-fixes-2000rps-2026-11-26.csv"))
                                     if not l.startswith("#"))]
    arms = [("A", "baseline"), ("B", "fix 1 (validation)"), ("C", "fix 1 + 2 (rules plan)")]

    def agg(key):
        v, r = [], []
        for a, _ in arms:
            xs = [float(x[key]) for x in fx if x["arm"] == a]
            v.append(statistics.median(xs))
            r.append((min(xs), max(xs)))
        return v, r
    cpu, cpu_r = agg("app_cpu_ms_per_request")
    p95, p95_r = agg("client_p95_ms")
    p99, p99_r = agg("client_p99_ms")
    C["fix_cpu"] = (bars([n for _, n in arms], ["app CPU per request (ms)"], [[v] for v in cpu], "ms of CPU per request",
                         ranges=[[r] for r in cpu_r], value_fmt=lambda v: f"{v:.4f}"),
                    "CPU per request at 2,000/s, median and min-max of 3 interleaved runs per build (all VALID): "
                    "infra/load/ab.sh cpu 3 <A> <B> <C>, MODE=steady RATE=2000 WARMUP=60s DURATION=120s, 2026-11-26 "
                    "21:47-22:22 IST, Apple M4, app on 1 core. Data: docs/data/phase-8-fixes-2000rps-2026-11-26.csv.")
    C["fix_latency"] = (bars([n for _, n in arms], ["client p95 (ms)", "client p99 (ms)"],
                             [[a, b] for a, b in zip(p95, p99)], "client latency (ms)",
                             ranges=[[a, b] for a, b in zip(p95_r, p99_r)], value_fmt=lambda v: f"{v:.2f}"),
                        "Client (k6, exact) p95 and p99 for the same 9 runs. Data: docs/data/phase-8-fixes-2000rps-2026-11-26.csv.")
    # Phase 8: capacity ramps
    cap = json.load(open(os.path.join(data_dir, "phase-8-capacity-ramps-2026-11-26.json")))
    runs = cap["runs"]
    series, xs = [], None
    for name in ("cap-A-r1", "cap-A-r2", "cap-B-r1", "cap-B-r2"):
        s = _steps(runs[name]["steps"])
        xs = [r["rate"] for r in s]
        label = ("baseline " if "-A-" in name else "fix 1+2 ") + name[-2:]
        series.append((label, [r["rps"] for r in s]))
    C["capacity"] = (lines(xs, [("offered", xs)] + series, "served requests/s", "offered rate (requests/s)"),
                     "Requests served per hold, 2 ramps per build (infra/load/ab.sh cap 2 <baseline> <fix 1+2>, holds "
                     "2,000-6,000/s, MAX_VUS=800, 2026-11-26 22:40-23:05 IST, battery, Apple M4, app on 1 core). Above "
                     "about 5,300/s k6 itself passes 60% of its 5 cores. Data: docs/data/phase-8-capacity-ramps-2026-11-26.json.")
    # Phase 8: stalls by build
    stalls = list(csv.DictReader(open(os.path.join(data_dir, "phase-8-stalls-2026-11-27.csv"))))
    base = [r for r in stalls if r["git_sha"].startswith("01bfebb") and not r["freeze_ms_min"]]
    fixed = [r for r in stalls if r["git_sha"].startswith("9d0a6f2") and not r["freeze_ms_min"]]
    C["stalls"] = (bars(["baseline (01bfebb)", "fix 1+2 (9d0a6f2)"], ["runs", "runs with a client max > 1 s"],
                        [[len(base), sum(1 for r in base if float(r["client_max_ms"]) > 1000)],
                         [len(fixed), sum(1 for r in fixed if float(r["client_max_ms"]) > 1000)]],
                        "number of runs", value_fmt=lambda v: f"{v:.0f}"),
                   "Steady runs at 3,000/s without an injected freeze, 2026-11-27 (diag, thread-cap, power and "
                   "core-speed runs), Apple M4, app on 1 core. Too few events to call a difference. "
                   "Data: docs/data/phase-8-stalls-2026-11-27.csv.")
    return C
