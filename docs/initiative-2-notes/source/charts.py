"""Charts for the Initiative 2 study book, generated ONLY from the recorded data files (standard library, SVG).

Each chart function returns (svg, caption). Every number is parsed from a file in docs/data (or, for the one fair
comparison with Initiative 1, from docs/initiative-1-notes/source/data and docs/data); the caption names the file,
the command, the hardware and the date as the file records them. The drawing helpers (bars, lines, axes) are the
Initiative 1 notes' own, copied so the two books stay independent; log-scale lines and time series are added here.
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


def bars(groups, series, values, ylabel, ranges=None, W=680, H=250, value_fmt=None, ymax=None):
    """values[g][s]; ranges[g][s] = (lo, hi) drawn as a whisker."""
    L, B, T, R = 58, 40, 14, 150
    vmax = max((ranges[g][s][1] if ranges else values[g][s]) for g in range(len(groups)) for s in range(len(series)))
    ymax = ymax or _nice_max(vmax * 1.1)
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




# ----------------------------------------------------------------------------------------------- Initiative 2 helpers
import math  # noqa: E402
import re  # noqa: E402


def log_lines(xs, series, ylabel, xlabel, W=680, H=270, ymin=0.1, ymax=1000.0):
    """series: [(label, mid[], lo[], hi[])] on a log10 y axis; the band lo-hi is shaded, mid is drawn as a line."""
    L, B, T, R = 58, 40, 14, 150
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="100%" font-family="{FONT}">']
    lo_e, hi_e = math.log10(ymin), math.log10(ymax)

    def py(v):
        v = min(max(v, ymin), ymax)
        return H - B - (H - B - T) * (math.log10(v) - lo_e) / (hi_e - lo_e)

    def px(i):
        return L + (W - L - R) * i / max(len(xs) - 1, 1)

    out.append(f'<line x1="{L}" y1="{H - B}" x2="{W - R}" y2="{H - B}" stroke="#52606d"/>'
               f'<line x1="{L}" y1="{T}" x2="{L}" y2="{H - B}" stroke="#52606d"/>')
    e = int(lo_e)
    while e <= hi_e:
        y = py(10 ** e)
        out.append(f'<line x1="{L}" y1="{y:.1f}" x2="{W - R}" y2="{y:.1f}" stroke="#e4e7eb"/>'
                   f'<text x="{L - 6}" y="{y:.1f}" font-size="9" text-anchor="end" dominant-baseline="middle" '
                   f'fill="#52606d">{_fmt(10 ** e)}</text>')
        e += 1
    out.append(f'<text x="14" y="{(T + H - B) / 2}" font-size="9.5" fill="#52606d" text-anchor="middle" '
               f'transform="rotate(-90 14 {(T + H - B) / 2})">{escape(ylabel)}</text>')
    for i, x in enumerate(xs):
        out.append(f'<text x="{px(i):.1f}" y="{H - B + 14}" font-size="9" text-anchor="middle" fill="#52606d">{escape(str(x))}</text>')
    out.append(f'<text x="{(L + W - R) / 2}" y="{H - 6}" font-size="9.5" text-anchor="middle" fill="#52606d">{escape(xlabel)}</text>')
    for k, (label, mid, lo, hi) in enumerate(series):
        c = COLORS[k]
        band = [(px(i), py(h)) for i, h in enumerate(hi)] + [(px(i), py(l)) for i, l in reversed(list(enumerate(lo)))]
        out.append(f'<polygon points="{" ".join(f"{a:.1f},{b:.1f}" for a, b in band)}" fill="{c}" fill-opacity="0.13"/>')
        out.append(f'<polyline fill="none" stroke="{c}" stroke-width="1.8" points="{" ".join(f"{px(i):.1f},{py(v):.1f}" for i, v in enumerate(mid))}"/>')
        for i, v in enumerate(mid):
            out.append(f'<circle cx="{px(i):.1f}" cy="{py(v):.1f}" r="2.6" fill="{c}"/>')
    out += _legend([(s[0], COLORS[k]) for k, s in enumerate(series)], W - R + 14, T + 4)
    out.append("</svg>")
    return "".join(out)


def timeseries(ts, series, ylabels, W=680, H=230, marks=()):
    """ts: seconds from the start; series: [(label, values[] or None)] each on its own y scale (left = first,
    right = second). marks: [(t, label)] drawn as vertical dashed lines."""
    L, B, T, R = 58, 36, 14, 64
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="100%" font-family="{FONT}">']
    tmax = max(ts) or 1

    def px(t):
        return L + (W - L - R) * t / tmax
    out.append(f'<line x1="{L}" y1="{H - B}" x2="{W - R}" y2="{H - B}" stroke="#52606d"/>')
    for t in range(0, int(tmax) + 1, 60):
        out.append(f'<text x="{px(t):.1f}" y="{H - B + 13}" font-size="9" text-anchor="middle" fill="#52606d">{t // 60}</text>')
    out.append(f'<text x="{(L + W - R) / 2}" y="{H - 4}" font-size="9.5" text-anchor="middle" fill="#52606d">minutes since the first reading</text>')
    for k, (label, vals) in enumerate(series):
        top = _nice_max(max(v for v in vals if v is not None) * 1.1)
        x_axis = L if k == 0 else W - R
        out.append(f'<line x1="{x_axis}" y1="{T}" x2="{x_axis}" y2="{H - B}" stroke="{COLORS[k]}"/>')
        for i in range(5):
            v = top * i / 4
            y = H - B - (H - B - T) * i / 4
            anchor, dx = ("end", -5) if k == 0 else ("start", 5)
            out.append(f'<text x="{x_axis + dx}" y="{y:.1f}" font-size="8.5" text-anchor="{anchor}" dominant-baseline="middle" '
                       f'fill="{COLORS[k]}">{_fmt(v)}</text>')
        pts = [(px(t), H - B - (H - B - T) * v / top) for t, v in zip(ts, vals) if v is not None]
        out.append(f'<polyline fill="none" stroke="{COLORS[k]}" stroke-width="1.8" points="{" ".join(f"{a:.1f},{b:.1f}" for a, b in pts)}"/>')
        rot = f"rotate(-90 {12 if k == 0 else W - 8} {(T + H - B) / 2})"
        out.append(f'<text x="{12 if k == 0 else W - 8}" y="{(T + H - B) / 2}" font-size="9" fill="{COLORS[k]}" '
                   f'text-anchor="middle" transform="{rot}">{escape(ylabels[k])}</text>')
    for t, label in marks:
        out.append(f'<line x1="{px(t):.1f}" y1="{T}" x2="{px(t):.1f}" y2="{H - B}" stroke="#c53030" stroke-dasharray="4 3"/>'
                   f'<text x="{px(t) + 3:.1f}" y="{T + 8}" font-size="8.5" fill="#c53030">{escape(label)}</text>')
    out.append("</svg>")
    return "".join(out)


def _read(data_dir, name):
    return open(os.path.join(data_dir, name)).read()


def _kv(line):
    return dict(re.findall(r"(\w+)=([^\s|\[]+)", line))


def _ms(s):
    """'190us' / '1.4ms' / '313.6ms' -> milliseconds."""
    s = s.strip()
    return float(s[:-2]) / 1000 if s.endswith("us") else float(s[:-2])


def all_charts(data_dir, i1_data_dir):
    C = {}
    # Phase 1: skew of the SYNTHETIC population
    prof = _read(data_dir, "i2-phase-1-workload-profile-2026-11-30.txt")
    writes = dict(re.findall(r"^\s+([\d.]+) \|\s+([\d.]+)\s*$", prof.split("== 5.")[1].split("== 6.")[0], re.M))
    reads = dict(re.findall(r"^\s+([\d.]+) \|\s+([\d.]+)\s*$", prof.split("== 6.")[1].split("== 7.")[0], re.M))
    keys = [k for k in writes if k in reads]
    C["skew"] = (bars([f"top {k}%" for k in keys], ["share of all writes (seeded)", "share of reads (model)"],
                      [[float(writes[k]), float(reads[k])] for k in keys], "% of the total", value_fmt=lambda v: f"{v:.1f}%", ymax=100),
                 "How skewed the SYNTHETIC population is: the share of writes held by the most active users (measured in "
                 "the seeded table) and the share of reads the model gives them (computed, not traffic). Data: "
                 "docs/data/i2-phase-1-workload-profile-2026-11-30.txt (workload-profile.sql on 5,000,000 seeded users, "
                 "2026-11-30, Apple M4, postgres:16-alpine).")
    # Phase 2: proof-of-concept benchmark, read p99 per store and rate (two runs)
    bench = _read(data_dir, "i2-phase-2-poc-benchmark-2026-11-30.txt").split("== Two-run summary")[1]
    rows = re.findall(r"^(postgres|cassandra|scylla)\s+(\d+) \| [^|]+\| ([\d.]+(?:us|ms)) / ([\d.]+(?:us|ms))", bench, re.M)
    rates = sorted({int(r[1]) for r in rows})
    series = []
    for store, label in (("postgres", "PostgreSQL 16"), ("cassandra", "Cassandra 5.0.9"), ("scylla", "ScyllaDB 2026.3.6")):
        pts = {int(r[1]): (_ms(r[2]), _ms(r[3])) for r in rows if r[0] == store}
        series.append((label, [pts[x][1] for x in rates], [min(pts[x]) for x in rates], [max(pts[x]) for x in rates]))
    C["bench_p99"] = (log_lines([f"{r:,}/s" for r in rates], series, "read p99 (ms, log scale)", "offered rate (open model)",
                                ymin=0.1, ymax=1000),
                      "Read p99 by store and offered rate, one store at a time on the same 2 cores and 2 GB: line = run poc-2, "
                      "band = the two runs (poc-1, poc-2). PostgreSQL is fastest up to 10,000/s; at 20,000/s one of its two "
                      "runs reached 313.6 ms. Data: docs/data/i2-phase-2-poc-benchmark-2026-11-30.txt (infra/bench/poc.sh "
                      "<run> <store> 2000 5000 10000 20000 40000; 2026-11-30 15:45-16:40 IST; Apple M4; SYNTHETIC 95/5 mix).")
    # Phase 6: the cutover ramp
    cut = _read(data_dir, "i2-phase-6-cutover-drill-2026-12-01.txt")
    steps = [(m.group(1), _kv(m.group(2))) for m in re.finditer(r"DRILL \S+ (shadow-0|at-1|at-10|at-50|at-100|rollback) RESULT window (.*)", cut)]
    pct = {"shadow-0": 0, "at-1": 1, "at-10": 10, "at-50": 50, "at-100": 100}
    ramp = [(n, kv) for n, kv in steps if n in pct]
    C["cutover_share"] = (bars([f"flag {pct[n]}%" for n, _ in ramp], ["users routed (flag)", "cache misses served by ScyllaDB"],
                               [[pct[n], float(kv["scylla_share"].rstrip("%"))] for n, kv in ramp], "%",
                               value_fmt=lambda v: f"{v:.2f}%".replace(".00%", "%")),
                          "The ramp: the flag routes a share of USERS; the share of cache misses ScyllaDB served runs a little "
                          "higher while the moved users' new cache namespace warms up. 300 requests/s, 70 s per step, 0 HTTP "
                          "5xx, 0 confirmed shadow mismatches. Data: docs/data/i2-phase-6-cutover-drill-2026-12-01.txt "
                          "(infra/cutover/cutover_drill.sh drill-1, 2026-12-01 22:16-22:34 IST, Apple M4).")
    # Phase 7: memory per million keys
    mem = _read(data_dir, "i2-phase-7-replica-memory-2026-12-02.txt")
    per = {}
    for m in re.finditer(r"RESULT (redis|dragonfly \(replica\)|dragonfly \(direct\)) MiB per million keys: ([\d.]+)", mem):
        per.setdefault(m.group(1), []).append(float(m.group(2)))
    names = [("redis", "Redis 7.4.12"), ("dragonfly (replica)", "Dragonfly v2.1.0 (replica)"), ("dragonfly (direct)", "Dragonfly (loaded directly)")]
    C["cache_memory"] = (bars([n for _, n in names], ["used_memory per million keys"], [[statistics.median(per[k])] for k, _ in names],
                              "MiB", ranges=[[(min(per[k]), max(per[k]))] for k, _ in names], value_fmt=lambda v: f"{v:.1f}"),
                         f"Memory per million 132-byte entitlement entries (the server's own used_memory), median and min-max of "
                         f"{len(per['redis'])} runs. Data: docs/data/i2-phase-7-replica-memory-2026-12-02.txt "
                         "(infra/dragonfly/replica_drill.sh million-1..3, 2026-12-02 19:51-19:53 IST, Apple M4, one core each).")
    # Phase 7: latency A/B
    ab = _read(data_dir, "i2-phase-7-cache-ab-2026-12-02.txt").split("all runs, VALID and INVALID")[0]

    def abrow(measure):
        m = re.search(re.escape(measure) + r"\s+([\d.]+) \[([\d.]+)-([\d.]+)\] n=\d+\s+([\d.]+) \[([\d.]+)-([\d.]+)\]", ab)
        return [float(m.group(i)) for i in range(1, 7)]
    p50, p99 = abrow("client p50 ms"), abrow("client p99 ms")
    C["cache_ab"] = (bars(["Redis (arm A)", "Dragonfly (arm B)"], ["client p50 (ms)", "client p99 (ms)"],
                          [[p50[0], p99[0]], [p50[3], p99[3]]], "client latency (ms)",
                          ranges=[[(p50[1], p50[2]), (p99[1], p99[2])], [(p50[4], p50[5]), (p99[4], p99[5])]],
                          value_fmt=lambda v: f"{v:.3f}"),
                     "The same k6 load against the app on Redis and on Dragonfly: median and min-max of 3 interleaved VALID "
                     "runs per arm; the ranges overlap (within noise). Data: docs/data/i2-phase-7-cache-ab-2026-12-02.txt "
                     "(MODE=steady RATE=2000 WARMUP=60s DURATION=120s infra/load/ab.sh p7cache 3 ..., 2026-12-02, AC power, Apple M4).")
    # Phase 8, drill 1: a backfill against a live source
    d1 = _read(data_dir, "i2-phase-8-drill1-backfill-store-kill-2026-12-02.txt")
    arms = []
    for name, label in (("none", "no backfill"), ("limited", "backfill 20,000 rows/s"), ("unlimited", "backfill unlimited")):
        app = _kv(re.search(rf"A {name}: cache_hit.*", d1).group(0))
        k6 = re.search(rf"A {name}: k6 RESULT.*?p99=([\d.]+)", d1).group(1)
        cpu = re.search(rf"A {name}: postgres CPU mid-window ([\d.]+)%", d1).group(1)
        arms.append((label, float(app["evaluate_p99_ms"]), float(k6), float(cpu)))
    C["backfill_load"] = (bars([a[0] for a in arms], ["app evaluate p99 (ms)", "k6 client p99 (ms)", "PostgreSQL CPU (%)"],
                               [[a[1], a[2], a[3]] for a in arms], "ms / %", value_fmt=lambda v: f"{v:.2f}"),
                          "What a backfill does to live traffic on its source: k6 at 1,000 requests/s, 40 s windows, Redis "
                          "flushed before each. The default rate limit leaves p99 unchanged; unlimited copying roughly doubles it. "
                          "Data: docs/data/i2-phase-8-drill1-backfill-store-kill-2026-12-02.txt (infra/drills/backfill_store_kill.sh "
                          "run-1 at d26b193, 2026-12-02, AC power, Apple M4).")
    # Phase 8, drill 2: the dashboard during a dual-write outage
    d2 = _read(data_dir, "i2-phase-8-drill2-dualwrite-faults-2026-12-03.txt")
    pts = re.findall(r"^(\d\d):(\d\d):(\d\d) ratio5m\[(?:value=([\d.e-]+)|none)\].*?outbox\[value=(\d+)\]", d2, re.M)
    t0 = None
    ts, owed, ratio = [], [], []
    for h, mi, s, r, o in pts:
        t = int(h) * 3600 + int(mi) * 60 + int(s)
        t0 = t if t0 is None else t0
        ts.append(t - t0)
        owed.append(float(o))
        ratio.append(float(r) * 100 if r else None)
    cut_at = re.search(r"DRILL (\d\d):(\d\d):(\d\d) 1\. 30000 events produced", d2)
    back = re.search(r"DRILL (\d\d):(\d\d):(\d\d) 1\. end of outage", d2)

    def rel(m):
        return int(m.group(1)) * 3600 + int(m.group(2)) * 60 + int(m.group(3)) - t0
    C["outage"] = (timeseries(ts, [("ScyllaDB writes owed (outbox rows)", owed), ("confirmed mismatch ratio, 5 min (%)", ratio)],
                              ["outbox rows owed", "mismatch ratio (%)"],
                              marks=[(rel(back) - float(re.search(r"end of outage \(([\d.]+) s\)", d2).group(1)), "link cut"),
                                     (rel(back), "link back")] if back else ()),
                   "The parity dashboard read every 10 s while the app's link to ScyllaDB was cut for 180 s under "
                   "DUAL_OLD_PRIMARY with 30,000 events: every write is owed in the outbox, the sampled mismatch ratio "
                   "rises, both fall back after the link returns. Data: docs/data/i2-phase-8-drill2-dualwrite-faults-2026-12-03.txt "
                   "(infra/drills/dualwrite_faults.sh run-2 at fc4a2cd, 2026-12-03, Apple M4).")
    # Phase 8, drill 4: rollback delays, three runs
    runs = []
    for f in ("i2-phase-8-drill4-rollback-before-fix-2026-12-02.txt", "i2-phase-8-drill4-rollback-before-read-timeout-2026-12-02.txt",
              "i2-phase-8-drill4-rollback-2026-12-03.txt"):
        text = _read(data_dir, f)
        name = re.search(r"drill rollback run (\S+): code (\S+) image \S+:(\w+)", text)
        delays = dict(re.findall(r"rb-(\w+): last ScyllaDB-served read ([\d.]+) s after", text))
        runs.append((f"{name.group(1)} ({name.group(3)})", delays))
    stepnames = [("1", "from 1%"), ("10", "from 10%"), ("50", "from 50%"), ("100", "from 100%"), ("strategy", "write strategy")]
    C["rollback"] = (bars([n for _, n in stepnames], [r[0] for r in runs],
                          [[float(r[1].get(k, 0)) for r in runs] for k, _ in stepnames], "seconds after the UPDATE",
                          value_fmt=lambda v: f"{v:.1f}"),
                     "Rollback: time from the UPDATE to the last read ScyllaDB served (polled every 0.5 s), three runs of "
                     "drill 4. Every one is within the 5 s flag refresh plus polling. Data: docs/data/i2-phase-8-drill4-rollback-*.txt "
                     "(infra/drills/cutover_rollback.sh, 2026-12-02 22:50 to 2026-12-03 09:38 IST, k6 500/s, Apple M4; the last two on battery).")
    # Phase 8, drill 4: a slow ScyllaDB, before and after the 50 ms read timeout
    slow = []
    for f, label in (("i2-phase-8-drill4-rollback-before-read-timeout-2026-12-02.txt", "1 s timeout (ca031ff)"),
                     ("i2-phase-8-drill4-rollback-2026-12-03.txt", "50 ms timeout (09ba540)")):
        line = re.search(r"3\. 50%, ScyllaDB slow:.*", _read(data_dir, f)).group(0)
        kv = _kv(line.split("RESULT client latency", 1)[1])
        thr = re.search(r"throughput=([\d.]+)", line).group(1)
        slow.append((label, float(kv["p50"]), float(kv["p99"]), float(thr)))
    C["slow_scylla"] = (log_lines(["k6 p50", "k6 p99"], [(s[0], [s[1], s[2]], [s[1], s[2]], [s[1], s[2]]) for s in slow],
                                  "client latency (ms, log scale)", "ScyllaDB +500 ms per response, 50% of reads routed to it",
                                  ymin=0.1, ymax=100000),
                        f"A slow ScyllaDB (toxiproxy +500 ms): with the write path's 1 s timeout the read path collapsed "
                        f"({slow[0][3]:.2f} requests/s served of 500); with a 50 ms read timeout and the PostgreSQL fallback it "
                        f"held {slow[1][3]:.2f}/s. Data: docs/data/i2-phase-8-drill4-rollback-before-read-timeout-2026-12-02.txt and "
                        "docs/data/i2-phase-8-drill4-rollback-2026-12-03.txt (cutover_rollback.sh before-2 and run-1, Apple M4).")
    # The one fair comparison with Initiative 1: the same harness at 2,000 requests/s
    fx = [r for r in csv.DictReader(l for l in open(os.path.join(i1_data_dir, "..", "..", "..", "data", "phase-8-fixes-2000rps-2026-11-26.csv"))
                                     if not l.startswith("#"))]
    c_arm = [float(r["client_p99_ms"]) for r in fx if r["arm"] == "C"]
    c50 = [float(r["client_p50_ms"]) for r in fx if r["arm"] == "C"] if "client_p50_ms" in fx[0] else None
    vals = [[statistics.median(c_arm)], [p99[0]], [p99[3]]]
    rng = [[(min(c_arm), max(c_arm))], [(p99[1], p99[2])], [(p99[4], p99[5])]]
    C["i1_vs_i2"] = (bars(["Initiative 1 final build\n(9d0a6f2 arm C, 2026-11-26)", "Initiative 2, Redis\n(3426d74, 2026-12-02)",
                           "Initiative 2, Dragonfly\n(3426d74, 2026-12-02)"], ["client p99 (ms)"], vals, "client p99 (ms)",
                          ranges=rng, value_fmt=lambda v: f"{v:.2f}"),
                     "The same harness and load at 2,000 requests/s (infra/load/ab.sh, MODE=steady RATE=2000 WARMUP=60s "
                     "DURATION=120s, app on 1 core, 3 interleaved VALID runs each, Apple M4): Initiative 1's final build "
                     "against Initiative 2's code on Redis and on Dragonfly. Data: docs/data/phase-8-fixes-2000rps-2026-11-26.csv "
                     "(arm C) and docs/data/i2-phase-7-cache-ab-2026-12-02.txt. Section 9.3 says what differs between the runs.")
    return C
