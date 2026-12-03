"""Measurement tables and data excerpts for the study book, parsed ONLY from the recorded files in docs/data.

render(name, data_dir) returns HTML. A table is built from the numbers in the file; an excerpt quotes the file's own
header (command, code, date, hardware) and its result lines verbatim, cut at a fixed width. Nothing is typed in.
"""
import os
import re
from html import escape as E


def _read(data_dir, name):
    return open(os.path.join(data_dir, name)).read()


def _table(headers, rows, widths=None, cls="small"):
    cols = "" if not widths else "<colgroup>" + "".join(f'<col style="width:{w}%">' for w in widths) + "</colgroup>"
    return (f'<table class="{cls}">{cols}<thead><tr>' + "".join(f"<th>{h}</th>" for h in headers) + "</tr></thead><tbody>"
            + "".join("<tr>" + "".join(f"<td>{c}</td>" for c in r) + "</tr>" for r in rows) + "</tbody></table>")


def _header(text, n=4):
    return [l[2:] for l in text.splitlines() if l.startswith("# ")][:n]


def excerpt(data_dir, name, patterns, width=170, header=3, limit=40):
    text = _read(data_dir, name)
    lines = [l for l in text.splitlines() if any(re.search(p, l) for p in patterns)][:limit]
    cut = [l if len(l) <= width else l[:width] + " ..." for l in lines]
    head = _header(text, header)
    return (f'<pre class="out"><b>docs/data/{E(name)}</b>\n' + E("\n".join("# " + h for h in head)) + "\n"
            + E("\n".join(cut)) + "</pre>")


def bench(data_dir):
    text = _read(data_dir, "i2-phase-2-poc-benchmark-2026-11-30.txt").split("== Two-run summary")[1]
    rows = []
    for m in re.finditer(r"^(postgres|cassandra|scylla)\s+(\d+) \| ([^|]+)\| ([^|]+)\| ([^|]+)\| ([^|]+)\| ([^|]+)\| ([^|]+)\| (\w+)", text, re.M):
        store, rate, p50, p99, p999, w50, w99, cpu, sat = (g.strip() for g in m.groups())
        rows.append([E(store), f"{int(rate):,}", E(p50), E(p99), E(p999), E(w99), E(cpu), E(sat)])
    return _table(["Store", "Rate /s", "read p50 (poc-1 / poc-2)", "read p99", "read p99.9", "write p99", "store CPU of 200%",
                   "saturated"], rows, [10, 8, 15, 15, 15, 14, 13, 10])


def cutover(data_dir):
    text = _read(data_dir, "i2-phase-6-cutover-drill-2026-12-01.txt")
    rows = []
    for m in re.finditer(r"DRILL \S+ (shadow-0|at-1|at-10|at-50|at-100|rollback) RESULT window (.*)", text):
        kv = dict(re.findall(r"(\w+)=([^\s\[]+|\[[^\]]*\])", m.group(2)))
        rows.append([E(m.group(1)), kv["reads_postgres"], kv["reads_scylla"], kv["scylla_share"],
                     f'{kv["postgres_p50_ms"]} / {kv["postgres_p99_ms"]}', f'{kv["scylla_p50_ms"]} / {kv["scylla_p99_ms"]}',
                     kv["shadow_comparisons"], E(kv["shadow_mismatches"]), kv.get("http_5xx", "?")])
    return _table(["Step", "misses from PostgreSQL", "from ScyllaDB", "ScyllaDB share", "PostgreSQL p50 / p99 ms",
                   "ScyllaDB p50 / p99 ms", "shadow compared", "shadow mismatches", "HTTP 5xx"], rows,
                  [10, 11, 10, 9, 13, 13, 10, 16, 8])


def rollback(data_dir):
    rows = []
    for f in ("i2-phase-8-drill4-rollback-before-fix-2026-12-02.txt", "i2-phase-8-drill4-rollback-before-read-timeout-2026-12-02.txt",
              "i2-phase-8-drill4-rollback-2026-12-03.txt"):
        text = _read(data_dir, f)
        run = re.search(r"drill rollback run (\S+): code \S+ image \S+:(\w+)", text)
        for step, sec in re.findall(r"rb-(\w+): last ScyllaDB-served read ([\d.]+) s after", text):
            k6 = re.search(rf"rb-{step}: k6 RESULT.*?p99=([\d.]+).*?dropped=(\d+)", text)
            rows.append([E(f"{run.group(1)} ({run.group(2)})"), E(step), sec, k6.group(1) if k6 else "-", k6.group(2) if k6 else "-"])
    return _table(["Run (image)", "Rollback from", "Last ScyllaDB read after the UPDATE (s)", "k6 p99 in the window (ms)",
                   "k6 dropped"], rows, [26, 16, 22, 20, 16])


SPECS = {
    "drill1": ("i2-phase-8-drill1-backfill-store-kill-2026-12-02.txt",
               [r"kill|KILL|resume|exit=|safe|lost|stored|checkpoint"]),
    "drill1_before": ("i2-phase-8-drill1-backfill-store-kill-before-fix-2026-12-02.txt",
                      [r"kill|KILL|resume|scan-.*exit=|lost|stored|checkpoint"]),
    "drill2_half": ("i2-phase-8-drill2-dualwrite-faults-before-fix-2026-12-02.txt", [r"2\. |half|usr-0200001|scan-2"]),
    "drill3": ("i2-phase-8-drill3-corrupt-rows-2026-12-03.txt", [r"^DRILL .*(scan-|reconcile|rebuil|corrupted|changed by)"]),
    "drill3_before": ("i2-phase-8-drill3-corrupt-rows-before-fix-2026-12-02.txt", [r"Exception|scan-|reconcile|1009|lt-511100"]),
    "drill5": ("i2-audit-drill5-flip-decommission-run-2-2026-12-03.txt",
               [r"refused as expected|accepted|applies NEW_ONLY|RESULT (reconcile|decommission)|k6 across|app across|batch b under|restore"]),
    "drill5_run1": ("i2-audit-drill5-flip-decommission-run-1-2026-12-03.txt", [r"FAILED|batch c|reconcile|sleep"]),
    "parity_drill": ("i2-phase-5-parity-drills-2026-11-30.txt", [r"frequent:|rare|found exactly|RESULT parity-scan"]),
    "outage_phase4": ("i2-phase-4-dualwrite-outage-drill-2026-11-30.txt", [r"RESULT|outbox|drain"]),
    "backfill_phase3": ("i2-phase-3-backfill-drill-2026-11-30.txt", [r"RESULT|SIGKILL|SIGTERM|resum|STOPPED"]),
    "switch_drill": ("i2-phase-7-switch-drill-2026-12-02.txt", [r"rollback|last Dragonfly|RESULT compare"]),
    "consistency": ("i2-phase-2-consistency-2026-11-30.txt", [r"RESULT|stale|QUORUM|ONE"]),
    "tombstones": ("i2-phase-2-tombstones-2026-11-30.txt", [r"RESULT|row|tombstone"]),
}


def render(name, data_dir):
    if name in ("bench", "cutover", "rollback"):
        return globals()[name](data_dir)
    f, pats = SPECS[name]
    return excerpt(data_dir, f, pats)
