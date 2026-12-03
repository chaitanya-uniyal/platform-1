#!/usr/bin/env python3
"""Turns one real `mvn -B clean verify` run into the data files the book's testing chapter reads.

    python3 collect_test_results.py <worktree> <maven-log> <date>      e.g. ... /tmp/wt verify.log 2026-12-03

Reads the Surefire and Failsafe XML reports and the JaCoCo CSV of each module in <worktree> and the Maven log, and
writes data/testcases-<date>.tsv (one row per test case), data/verify-classes-<date>.txt (the log's per-class lines)
and data/verify-<date>.txt (totals, coverage per module, build result, timing). Nothing is typed by hand.
"""
import csv
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
MODULES = ["migration-core", "discount-service", "migration-toolkit"]


def main():
    wt, log_path, date = sys.argv[1:4]
    log = open(log_path, errors="replace").read()
    rows = []
    for module in MODULES:
        for kind, folder in (("unit", "surefire-reports"), ("integration", "failsafe-reports")):
            for path in sorted(glob.glob(os.path.join(wt, module, "target", folder, "TEST-*.xml"))):
                suite = ET.parse(path).getroot()
                for case in suite.iter("testcase"):
                    status = "pass"
                    for tag in ("failure", "error", "skipped"):
                        if case.find(tag) is not None:
                            status = {"failure": "FAIL", "error": "ERROR", "skipped": "skipped"}[tag]
                    rows.append([kind, module, case.get("classname"), case.get("name"), case.get("time"), status])
    data = os.path.join(HERE, "data")
    with open(os.path.join(data, f"testcases-{date}.tsv"), "w", newline="") as f:
        w = csv.writer(f, delimiter="\t", lineterminator="\n")
        w.writerow(["type", "module", "class", "method", "seconds", "status"])
        w.writerows(rows)
    per_class = [l.split("] ", 1)[1] for l in log.splitlines() if re.search(r"Tests run: .* -- in ", l)]
    open(os.path.join(data, f"verify-classes-{date}.txt"), "w").write("\n".join(per_class) + "\n")

    out = [l for l in log.splitlines() if l.startswith(("start ", "end ", "exit="))]
    head = re.search(r"Reactor Summary.*?(?=\[INFO\] -{20,}\n\[INFO\] Total time)", log, re.S)
    lines = []
    for module in MODULES:
        cases = [r for r in rows if r[1] == module]
        unit = [r for r in cases if r[0] == "unit"]
        it = [r for r in cases if r[0] == "integration"]
        bad = [r for r in cases if r[5] in ("FAIL", "ERROR")]
        skipped = [r for r in cases if r[5] == "skipped"]
        cov = coverage(wt, module)
        lines.append(f"{module:18} unit {len(unit):3}  integration {len(it):3}  failed {len(bad)}  skipped {len(skipped)}   {cov}")
    py = re.findall(r"^(Ran \d+ tests? in [\d.]+s)\n\n(OK.*)$", open(log_path.replace(".log", "-python.log")).read(), re.M) \
        if os.path.exists(log_path.replace(".log", "-python.log")) else []
    summary = [l for l in log.splitlines() if re.search(r"\[INFO\] (BUILD SUCCESS|BUILD FAILURE|Total time|All coverage)", l)
               or re.search(r"\[(INFO|ERROR|WARNING)\] Tests run: \d+, Failures: \d+, Errors: \d+, Skipped: \d+$", l)
               or "Rule violated" in l]
    text = [f"$ mvn -B clean verify     (git worktree at {commit(wt)}; Apple M4, 10 cores, 16 GB, Docker Desktop 8 GB)"] + out + \
           ["", "per module (from the Surefire/Failsafe XML reports and target/site/jacoco/jacoco.csv):"] + lines + \
           ["", "Maven's own summary lines (Surefire then Failsafe, per module in build order):"] + \
           [re.sub(r"^\[(\w+)\] ", "", l) for l in summary]
    if py:
        text += ["", "$ python3 -m unittest discover -s discount-service/analysis"] + [f"{a}  {b}" for a, b in py]
    promtool = log_path.replace(".log", "-promtool.log")
    if os.path.exists(promtool):
        text += ["", "$ promtool test rules infra/prometheus/rules_test.yml"] + \
                [l for l in open(promtool).read().splitlines() if l.strip()][-2:]
    open(os.path.join(data, f"verify-{date}.txt"), "w").write("\n".join(text) + "\n")
    print(f"{len(rows)} test cases; " + "; ".join(lines))


def coverage(wt, module):
    path = os.path.join(wt, module, "target", "site", "jacoco", "jacoco.csv")
    if not os.path.exists(path):
        return "coverage: no report"
    lm = lc = bm = bc = 0
    for r in csv.DictReader(open(path)):
        lm += int(r["LINE_MISSED"]); lc += int(r["LINE_COVERED"])
        bm += int(r["BRANCH_MISSED"]); bc += int(r["BRANCH_COVERED"])
    return f"lines {lc}/{lc + lm} = {100 * lc / (lc + lm):.2f}%  branches {bc}/{bc + bm} = {100 * bc / (bc + bm):.2f}%"


def commit(wt):
    head = open(os.path.join(wt, ".git")).read().strip() if os.path.isfile(os.path.join(wt, ".git")) else ""
    gitdir = head.split("gitdir: ", 1)[1] if head.startswith("gitdir: ") else os.path.join(wt, ".git")
    return open(os.path.join(gitdir, "HEAD")).read().strip()[:7]


if __name__ == "__main__":
    main()
