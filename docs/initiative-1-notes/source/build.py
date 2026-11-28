#!/usr/bin/env python3
"""Builds the Initiative 1 study book: chapters/*.html + facts extracted from the repo -> book.html -> PDF (Chrome).

    python3 build.py [--out <pdf>] [--keep <dir>]

Every class, method, table, column, config key and test name in the book comes from the code, the migrations, the
data snapshots in data/ or the captured command outputs in samples/; chapters only reference them through markers:
  {{classes}} {{schema}} {{migrations}} {{config}} {{flags}} {{kafka_config}} {{redis_keys}} {{lua:reserve}}
  {{tests}} {{test_totals}} {{matrix}} {{matrix_summary}} {{sample:<name>}} {{body:<TestClass>#<method>}}
  {{diagram:<name>}} {{chart:<name>}} {{toc}}
Standard library only, plus Google Chrome (print to PDF) and swift (PDFKit, for the table-of-contents page numbers).
"""
import csv
import glob
import html
import json
import os
import re
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
SVC = os.path.join(REPO, "discount-service")
MAIN = os.path.join(SVC, "src", "main", "java", "com", "platform1", "discount")
TEST = os.path.join(SVC, "src", "test", "java", "com", "platform1", "discount")
RES = os.path.join(SVC, "src", "main", "resources")
DATA = os.path.join(HERE, "data")
CHROME = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
sys.path.insert(0, HERE)
import charts  # noqa: E402
import diagrams  # noqa: E402

E = html.escape


def table(headers, rows, cls="", widths=None):
    cols = "" if not widths else "<colgroup>" + "".join(f'<col style="width:{w}%">' for w in widths) + "</colgroup>"
    head = "".join(f"<th>{h}</th>" for h in headers)
    body = "".join("<tr>" + "".join(f"<td>{c}</td>" for c in r) + "</tr>" for r in rows)
    return f'<table class="{cls}">{cols}<thead><tr>{head}</tr></thead><tbody>{body}</tbody></table>'


def code(s):
    return f"<code>{E(s)}</code>"


# ----------------------------------------------------------------------------------------------- code extraction
def java_types():
    """[(package, name, kind, first sentence of its Javadoc)] for every main source file."""
    out = []
    for path in sorted(glob.glob(os.path.join(MAIN, "**", "*.java"), recursive=True)):
        rel = os.path.relpath(path, MAIN)
        pkg = os.path.dirname(rel).replace(os.sep, ".") or "(root)"
        src = open(path).read()
        name = os.path.basename(path)[:-5]
        m = re.search(r"public\s+(?:final\s+|abstract\s+|sealed\s+)*(class|record|interface|enum|@interface)\s+" + name, src)
        kind = m.group(1) if m else "class"
        doc = ""
        dm = re.search(r"/\*\*(.*?)\*/\s*(?:@[\w.]+(?:\([^)]*\))?\s*)*public\s+(?:final\s+|abstract\s+|sealed\s+)*"
                       r"(?:class|record|interface|enum|@interface)\s+" + name, src, re.S)
        if dm:
            text = re.sub(r"\s*\*\s?", " ", dm.group(1))
            text = re.sub(r"\{@(?:code|link|linkplain)\s+([^}]*)\}", r"\1", text)
            text = re.sub(r"<[^>]+>", "", text).strip()
            doc = first_sentence(text)
        out.append((pkg, name, kind, doc))
    return out


def first_sentence(text, limit=170):
    """The Javadoc's first sentence, colon included (a first version cut at ':' and showed "Retryable:");
    for a record documented only by @param tags, the names of its settings."""
    params = re.findall(r"@param\s+(\w+)", text)
    text = text.split("@param")[0].strip()
    if not text:
        return "Settings: " + ", ".join(params) if params else ""
    m = re.search(r"^(.*?[.!?])(\s|$)", text, re.S)
    sentence = (m.group(1) if m else text).strip()
    if len(sentence) > limit:
        sentence = sentence[:limit].rsplit(" ", 1)[0] + " ..."
    return sentence


def class_map():
    rows, last = [], None
    for pkg, name, kind, doc in java_types():
        rows.append([E(pkg) if pkg != last else "", code(name), kind, E(doc) or "<span class=muted>(no Javadoc)</span>"])
        last = pkg
    return table(["Package", "Type", "Kind", "What it does (first sentence of its Javadoc)"], rows, "small", [11, 24, 8, 57])


def migrations():
    rows = []
    for path in sorted(glob.glob(os.path.join(RES, "db", "migration", "V*.sql"))):
        sql = open(path).read()
        created = re.findall(r"CREATE TABLE (?:IF NOT EXISTS )?(\w+)", sql, re.I)
        other = sorted(set(re.findall(r"(?:ALTER TABLE|INSERT INTO|CREATE (?:UNIQUE )?INDEX \w+ ON|CREATE TRIGGER \w+.*?ON)\s+(\w+)",
                                      sql, re.I | re.S)) - set(created))
        rows.append([code(os.path.basename(path)), ", ".join(code(t) for t in created) or "-",
                     ", ".join(code(t) for t in other) or "-"])
    return table(["Migration", "Creates tables", "Also changes / seeds"], rows, "small", [38, 31, 31])


def created_in():
    m = {}
    for path in sorted(glob.glob(os.path.join(RES, "db", "migration", "V*.sql"))):
        for t in re.findall(r"CREATE TABLE (?:IF NOT EXISTS )?(\w+)", open(path).read(), re.I):
            m.setdefault(t, os.path.basename(path).split("__")[0])
    return m


def schema():
    cols = list(csv.reader(open(os.path.join(DATA, "schema-columns.tsv")), delimiter="\t"))
    cons = list(csv.reader(open(os.path.join(DATA, "schema-constraints.tsv")), delimiter="\t"))
    idx = list(csv.reader(open(os.path.join(DATA, "schema-indexes.tsv")), delimiter="\t"))
    where = created_in()
    out = []
    for t in sorted({c[0] for c in cols} - {"flyway_schema_history"}):
        rows = [[code(c[2]), E(c[3]), "" if c[4] == "YES" else "NOT NULL", E(c[5][:40])] for c in cols if c[0] == t]
        cs = "; ".join(f"{code(c[1])} {E(c[2])}" for c in cons if c[0] == t)
        ix = "; ".join(code(i[1]) for i in idx if i[0] == t)
        out.append(f'<div class="keep"><h4>{code(t)} <span class="muted">(created in {where.get(t, "?")})</span></h4>'
                   + table(["Column", "Type", "Null", "Default"], rows, "small schema", [30, 26, 16, 28])
                   + f'<p class="tiny"><b>Constraints:</b> {cs or "-"}<br><b>Indexes:</b> {ix or "-"}</p></div>')
    return '<div class="two">' + "".join(out) + "</div>"


def yaml_flat(path):
    """Flattens the subset of YAML used in application*.yml: key: value  # comment (2-space indentation)."""
    out, stack = [], []
    for line in open(path):
        if not line.strip() or line.strip().startswith("#") or line.strip().startswith("- "):
            continue
        indent = len(line) - len(line.lstrip(" "))
        m = re.match(r"\s*([\"'\[\]\w.\-]+):\s*(.*)$", line.rstrip("\n"))
        if not m:
            continue
        key, rest = m.group(1).strip("\"'"), m.group(2)
        value, _, comment = rest.partition(" #")
        while stack and stack[-1][0] >= indent:
            stack.pop()
        stack.append((indent, key))
        if value.strip() and not value.strip().startswith(">"):
            out.append((".".join(k for _, k in stack), value.strip(), comment.strip()))
    return out


def config():
    rows = [[code(k), code(v), E(c)] for k, v, c in yaml_flat(os.path.join(RES, "application.yml"))]
    return table(["Property (application.yml)", "Value", "Why (the comment in the file)"], rows, "small cfg", [36, 18, 46])


def kafka_config():
    keep = [r for r in yaml_flat(os.path.join(RES, "application.yml")) if r[0].startswith(("spring.kafka", "events"))]
    return table(["Property", "Value", "Why"], [[code(k), code(v), E(c)] for k, v, c in keep], "small", [38, 17, 45])


def flags():
    sql = open(os.path.join(RES, "db", "migration", "V6__feature_flags.sql")).read()
    return f'<pre class="code">{E(sql.strip())}</pre>'


def redis_keys():
    rows = []
    for path in sorted(glob.glob(os.path.join(MAIN, "**", "*.java"), recursive=True)):
        src = open(path).read()
        for m in re.finditer(r'static final String (\w+)\s*=\s*"([^"]*(?::|__)[^"]*)"', src):
            name, val = m.group(1), m.group(2)
            if any(s in name for s in ("PREFIX", "ABSENT", "KEY", "SENTINEL")) or val.endswith(":"):
                rows.append([code(os.path.basename(path)[:-5] + "." + name), code(val)])
    return table(["Constant (in the code)", "Value"], rows, "small", [55, 45])


def lua(name):
    return f'<pre class="code">{E(open(os.path.join(RES, "budget", name + ".lua")).read().strip())}</pre>'


def test_doc(cls):
    path = glob.glob(os.path.join(TEST, "**", cls + ".java"), recursive=True)
    if not path:
        return ""
    src = open(path[0]).read()
    dm = re.search(r"/\*\*(.*?)\*/\s*(?:@[\w.]+(?:\([^)]*\))?\s*)*(?:public\s+)?(?:final\s+)?class\s+" + cls, src, re.S)
    if not dm:
        return ""
    text = re.sub(r"\s*\*\s?", " ", dm.group(1))
    text = re.sub(r"\{@(?:code|link)\s+([^}]*)\}", r"\1", text)
    text = re.sub(r"<[^>]+>", "", text).strip()
    return first_sentence(text)


# What each test class proves, in one line, written from its test method names (listed in the same table), for the
# classes whose Javadoc is missing or ends in a colon. Used only where the class has no usable Javadoc sentence.
PROVES = {
    "BucketingTest": "Murmur3 bucketing is deterministic, unsigned, in 0-99 and matches the reference implementation; Math.abs is unsafe",
    "CachedRuleCatalogTest": "Rules are served from memory, refreshed in the background, kept on a failed refresh; invalid rules are not served",
    "DiscountControllerTest": "The evaluate API: precedence, tiers, every validation rule, correlation IDs, probes and the shadow metric name",
    "DiscountServiceApplicationTests": "The Spring context starts",
    "EntitlementCacheIT": "Real Redis: cache-aside fill, negative sentinel TTL, jittered TTLs, single-flight under 32 concurrent misses",
    "EntitlementRepositoryIT": "Real PostgreSQL: upsert-if-newer rejects stale and duplicate versions",
    "EntitlementTest": "The ADR 0001 rules: refunds count, cancelling the only order restores eligibility, stale events are ignored",
    "EvaluateIoBudgetIT": "No N+1: 40 items cost one entitlement lookup and no rule queries once warm",
    "ExperimentCatalogIT": "Real PostgreSQL: the running experiment loads from JSONB, only one may run, an invalid one is not served",
    "ExperimentCatalogTest": "Experiment definitions are validated, refreshed and kept on failure; nothing is served when none runs",
    "ExperimentPropertiesTest": "Experiment settings default correctly and an explicit zero is rejected",
    "ExperimentTest": "Bucket ranges per variant: traffic ramps never move an enrolled user; invalid weights are rejected",
    "ExposureLoggerIT": "Real PostgreSQL: one exposure row per user and experiment under concurrency; timeouts retried with the original time",
    "ExposureLoggerTest": "The async logger: batching, dedupe in memory, retries, bounded queue that drops, shutdown deadline",
    "FeatureFlagsIT": "Real PostgreSQL: the seeded flag, updates seen after invalidate, updated_at trigger, percentage check",
    "FeatureFlagsTest": "The 5 s flag cache: fallback when missing, last known flags on failure, one retry per interval",
    "FirstOrderPolicyTest": "Which order statuses count, case by case (ADR 0001)",
    "FlagStateTest": "The rollout ramp: 0 and 100%, raising only adds users, independent of experiment arms",
    "ItemsValidatorTest": "Fix 1 equals the old annotations (paths, messages in two locales) on edge cases and 3,000 generated requests",
    "LegacyEntitlementReaderTest": "The legacy definition counts cancelled and guest orders, unlike ADR 0001",
    "LoadMetricsIT": "The series needed to find a load bottleneck are exported",
    "OrderEventParserTest": "Valid events parse; garbage and invariant violations are rejected",
    "PricingTest": "HALF_UP rounding to two decimals",
    "RedemptionControllerTest": "HTTP mapping: 201, replay 200, 409, 404, 422 and 400 for bad keys and bodies",
    "RedisBudgetLedgerIT": "The Lua ledger: caps, races, release, fencing against stale reloads, rebuild after losing Redis",
    "RepeatTierTest": "Order-count boundaries of the repeat tiers",
    "RuleValidationTest": "Rule params are validated per type (missing or non-numeric percent, product lists)",
    "RulesEnginePlanTest": "Fix 2 picks what the old per-item code picked, on 80,000 random comparisons",
    "RulesEngineTest": "Precedence, priority, ties by rule ID, active windows, the cap, campaign product lists",
    "ShadowComparatorTest": "Shadow comparisons: counted by field and cause, never fail or block the request",
    "SqlBudgetLedgerIT": "The SQL ledger: caps, races for the last units, release, no trace on rejection",
    "TtlTest": "TTL jitter stays in its band and spreads expiries",
    "VariantTest": "Variant overrides change only their keys and never mutate the shared rules",
}


def humanize(method):
    m = re.sub(r"\(.*", "", method)
    words = re.sub(r"(?<=[a-z0-9])(?=[A-Z])", " ", m).lower()
    return words


def testcases():
    return list(csv.DictReader(open(os.path.join(DATA, "testcases-2026-11-28.tsv")), delimiter="\t"))


def tests():
    tc = testcases()
    by = {}
    for r in tc:
        by.setdefault((r["type"], r["class"].split(".")[-1]), []).append(r["method"])
    rows = []
    for (kind, cls), methods in sorted(by.items(), key=lambda x: (x[0][0] != "unit", x[0][1])):
        uniq = []
        for m in methods:
            base = re.sub(r"\(.*", "", m)
            if base not in uniq:
                uniq.append(base)
        doc = test_doc(cls)
        proves = PROVES.get(cls) or doc
        rows.append([code(cls), {"integration": "IT"}.get(kind, kind), f"{len(methods)}", E(proves) or "<span class=muted>(see methods)</span>",
                     "<br>".join(code(m) for m in uniq)])
    py = [l.strip() for l in open(os.path.join(DATA, "python-tests-2026-11-28.txt")) if l.startswith("test")]
    rows.append([code("test_ab_analysis.py"), "Python", str(len(py)), "The analysis script: SRM check, z-test, A/A "
                 "calibration, power", "<br>".join(code(l.split(" ")[0]) for l in py)])
    return table(["Test class", "Type", "N", "What it proves", "Test methods (exact names): input → expected"],
                 rows, "small tests", [17, 8, 5, 25, 45])


def test_totals():
    return f'<pre class="out">{E(open(os.path.join(DATA, "verify-2026-11-28.txt")).read().strip())}\n' \
           f'{E(open(os.path.join(DATA, "coverage-2026-11-28.txt")).read().strip())}</pre>'


def body(ref):
    cls, method = ref.split("#")
    path = glob.glob(os.path.join(TEST, "**", cls + ".java"), recursive=True)[0]
    src = open(path).read()
    m = re.search(r"\n(\s*)(?:@\w+(?:\([^)]*\))?\s*)*void\s+" + method + r"\s*\(", src)
    if not m:
        raise SystemExit(f"build.py: no method {ref}")
    start = src.rfind("\n", 0, m.start() + 1)
    i = src.index("{", m.end())
    depth, j = 0, i
    while True:
        if src[j] == "{":
            depth += 1
        elif src[j] == "}":
            depth -= 1
            if depth == 0:
                break
        j += 1
    text = src[start + 1:j + 1]
    lines_ = text.split("\n")
    pad = min(len(l) - len(l.lstrip()) for l in lines_ if l.strip())
    return f'<pre class="code">{E(chr(10).join(l[pad:] for l in lines_))}</pre>' \
           f'<p class="caption">{code(os.path.relpath(path, REPO))}</p>'


def result(ref):
    """The real outcome of one test (class result line + the method's cases) from the 2026-11-28 clean verify."""
    cls, _, method = ref.partition("#")
    lines_ = [l.strip() for l in open(os.path.join(DATA, "verify-classes-2026-11-28.txt")) if l.strip().endswith("." + cls)]
    cases = [r for r in testcases() if r["class"].endswith("." + cls) and (not method or r["method"].split("(")[0] == method)]
    text = "\n".join(lines_ + [f"  {r['method']}: {r['status']} in {r['seconds']} s" for r in cases])
    return f'<pre class="out">$ mvn -B clean verify   (commit 1f93161, 2026-11-28 13:58-13:59 IST)\n{E(text)}</pre>'


def layout_json(raw):
    """Line breaks between array elements only. The text is never re-parsed, so every value stays exactly as the
    service sent it (re-parsing turned "discountPercent":20.00 into 20.0 in the first build)."""
    out, depth, in_str, esc = [], 0, False, False
    for ch in raw:
        out.append(ch)
        if in_str:
            esc = (ch == "\\" and not esc)
            if ch == '"' and not esc:
                in_str = False
            continue
        if ch == '"':
            in_str = True
        elif ch == "[":
            depth += 1
            out.append("\n" + "  " * depth)
        elif ch == "]":
            depth -= 1
        elif ch == "," and out[-2] == "}" and depth > 0:
            out.append("\n" + "  " * depth)
    return "".join(out)


def sample(name, maxlines=40):
    text = open(os.path.join(HERE, "samples", name + ".txt")).read().rstrip()
    lines_ = text.split("\n")
    if len(lines_) > maxlines:
        lines_ = lines_[:maxlines] + [f"... ({len(lines_) - maxlines} more lines in samples/{name}.txt)"]
    out = []
    for l in lines_:
        if re.match(r"(Date|Transfer-Encoding|Connection|Vary|Keep-Alive): ", l):
            continue   # transport noise; status, Content-Type, correlation and replay headers stay
        if l.startswith("# captured"):
            continue
        if l.startswith("{") and l.endswith("}"):
            l = layout_json(l)
        out.append(l)
    return f'<pre class="out">{E(chr(10).join(out))}</pre>'


def matrix_rows():
    ns = {}
    exec(open(os.path.join(DATA, "audit_matrix.py")).read(), ns)
    return ns["ROWS"]


def matrix():
    rows = []
    for line, req, impl, tst, ev, st, gap in matrix_rows():
        cls = {"VERIFIED": "ok", "PARTIAL": "part", "UNVERIFIED": "unv", "MISSING": "miss"}[st]
        rows.append([str(line) if line else "-", E(req), E(impl), E(tst), ev, f'<span class="st {cls}">{st}</span>'
                     + (f"<br><span class=muted>{E(gap)}</span>" if gap else "")])
    return table(["Plan line", "Requirement", "Implemented in", "Proved by", "Ev.", "Status"], rows, "small matrix",
                 [5, 22, 22, 27, 5, 19])


def matrix_summary():
    rows = matrix_rows()
    c = {}
    for r in rows:
        c[r[5]] = c.get(r[5], 0) + 1
    return ", ".join(f"<b>{v}</b> {k}" for k, v in sorted(c.items(), key=lambda x: -x[1])) + f" of {len(rows)} requirements"


# ----------------------------------------------------------------------------------------------- HANDBOOK sections
HANDBOOK = os.path.join(REPO, "docs", "HANDBOOK.md")


def inline(s):
    s = E(s)
    s = re.sub(r"`([^`]+)`", lambda m: f"<code>{m.group(1)}</code>", s)
    s = re.sub(r"\*\*([^*]+)\*\*", r"<b>\1</b>", s)
    s = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", r"\1", s)   # links become their text (the files are named in the text)
    return s


def md(text):
    """The Markdown subset HANDBOOK.md uses: tables, bullets (nested by 2 spaces), numbered lists, fences, paragraphs."""
    out, lines_, i = [], text.split("\n"), 0
    while i < len(lines_):
        line = lines_[i]
        if line.startswith("```"):
            j = i + 1
            while j < len(lines_) and not lines_[j].startswith("```"):
                j += 1
            out.append(f'<pre class="code">{E(chr(10).join(lines_[i + 1:j]))}</pre>')
            i = j + 1
        elif line.startswith("|"):
            rows = []
            while i < len(lines_) and lines_[i].startswith("|"):
                cells = [c.strip() for c in lines_[i].strip().strip("|").split(" | ")]
                if not all(re.fullmatch(r":?-{3,}:?", c) for c in cells):
                    rows.append(cells)
                i += 1
            head, body_ = rows[0], rows[1:]
            out.append(table([inline(h) for h in head], [[inline(c) for c in r] for r in body_], "small"))
        elif re.match(r"\s*(- |\d+\. )", line):
            items = []
            while i < len(lines_) and (re.match(r"\s*(- |\d+\. )", lines_[i]) or
                                      (lines_[i].startswith("  ") and lines_[i].strip())):
                l = lines_[i]
                m = re.match(r"(\s*)(- |\d+\. )(.*)", l)
                if m:
                    items.append([len(m.group(1)) // 2, m.group(3)])
                else:
                    items[-1][1] += " " + l.strip()
                i += 1
            html_, depth = "", -1
            for d, t in items:
                while depth < d:
                    html_ += "<ul>"
                    depth += 1
                while depth > d:
                    html_ += "</ul>"
                    depth -= 1
                html_ += f"<li>{inline(t)}</li>"
            out.append(html_ + "</ul>" * (depth + 1))
        elif line.strip():
            para = [line]
            i += 1
            while i < len(lines_) and lines_[i].strip() and not re.match(r"(\s*- |\d+\. |\||```|#)", lines_[i]):
                para.append(lines_[i])
                i += 1
            out.append(f"<p>{inline(' '.join(p.strip() for p in para))}</p>")
            continue
        else:
            i += 1
    return "\n".join(out)


def phase_sections():
    text = open(HANDBOOK).read()
    parts = re.split(r"^## (Initiative 1, Phase \d+: .*)$", text, flags=re.M)
    phases = []
    for k in range(1, len(parts), 2):
        title, content = parts[k], parts[k + 1].split("\n---")[0]
        subs = dict(re.findall(r"^### (.+?)\n(.*?)(?=^### |\Z)", content, re.S | re.M))
        phases.append((title.replace("Initiative 1, ", ""), subs))
    return phases


def handbook(sub):
    out = []
    for title, subs in phase_sections():
        body_ = subs.get(sub, "").strip()
        if sub == "Failure experiments" and not body_:
            continue
        out.append(f'<h3>{E(title)}</h3>' + (md(body_) if body_ else '<p class="muted">(none recorded)</p>'))
    return "".join(out)


def handbook_top(heading):
    text = open(HANDBOOK).read()
    m = re.search(r"^## " + re.escape(heading) + r"\n(.*?)(?=^## |\Z)", text, re.S | re.M)
    return md(m.group(1).split("\n---")[0].strip()) if m else ""


# ----------------------------------------------------------------------------------------------- assembly
def assemble(toc_pages=None):
    chapters = sorted(glob.glob(os.path.join(HERE, "chapters", "*.html")))
    text = "\n".join(open(p).read() for p in chapters)
    chart_set = charts.all_charts(os.path.join(REPO, "docs", "data"))
    fig = [0]

    def figure(svg, caption):
        fig[0] += 1
        return f'<figure class="keep">{svg}<figcaption>Figure {fig[0]}. {E(caption)}</figcaption></figure>'

    def repl(m):
        k = m.group(1)
        if k.startswith("diagram:"):
            name = k.split(":", 1)[1]
            cap = DIAGRAM_CAPTIONS.get(name, name)
            return figure(diagrams.render(name), cap)
        if k.startswith("chart:"):
            svg, cap = chart_set[k.split(":", 1)[1]]
            return figure(svg, cap.replace("Z UTC", "Z"))
        if k.startswith("sample:"):
            return sample(k.split(":", 1)[1])
        if k.startswith("body:"):
            return body(k.split(":", 1)[1])
        if k.startswith("result:"):
            return result(k.split(":", 1)[1])
        if k.startswith("lua:"):
            return lua(k.split(":", 1)[1])
        if k.startswith("handbook:"):
            return handbook(k.split(":", 1)[1].replace("_", " "))
        if k.startswith("handbook_top:"):
            return handbook_top(k.split(":", 1)[1].replace("_", " "))
        if k == "toc":
            return "{{toc}}"
        return {"classes": class_map, "schema": schema, "migrations": migrations, "config": config, "flags": flags,
                "kafka_config": kafka_config, "redis_keys": redis_keys, "tests": tests, "test_totals": test_totals,
                "matrix": matrix, "matrix_summary": matrix_summary}[k]()
    text = re.sub(r"\{\{([\w:#.\-]+)\}\}", repl, text)
    heads = [h for h in re.findall(r'<h1 id="(c\d+)">(.*?)</h1>', text) if h[0] != "c0"]   # not the contents itself
    items = "".join(f'<li><a href="#{i}">{t}</a><span class="pg">{(toc_pages or {}).get(i, "")}</span></li>' for i, t in heads)
    text = text.replace("{{toc}}", f'<ol class="toc">{items}</ol>')
    css = open(os.path.join(HERE, "style.css")).read()
    return f'<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Initiative 1 study notes</title>' \
           f'<style>{css}</style></head><body>{text}</body></html>', heads


DIAGRAM_CAPTIONS = {
    "components": "Components and who calls whom (Initiative 1 as built). Blue: this service; green: data stores; "
                  "orange: outside callers and the simulated order service; purple: infrastructure. The consumer also evicts the user's Redis key after each commit (Figure 2).",
    "read_write": "The read path and the write path are separate: reads never call the order service, writes reach "
                  "the read side only through the database and one cache eviction.",
    "program_flow": "End-to-end program flow: start-up, then the three entry points (evaluate, redeem, order event).",
    "seq_evaluate": "Sequence: POST /v1/discounts/evaluate with a cache hit, a negative hit, a miss and a Redis failure.",
    "seq_event": "Sequence: an orders.placed event: unknown user (retry, then DLT), duplicate, new and late events.",
    "seq_redeem": "Sequence: POST /v1/redemptions: the idempotency key is claimed first, then the budget (Option A "
                  "SQL or Option B Redis Lua).",
    "experiment_rollout": "Experiment bucketing (left) and the rollout ramp with shadow mode (right) share one hash.",
    "kafka_topology": "Kafka topology: main topic, one retry topic with a fixed delay, one dead-letter topic.",
}


def chrome_pdf(html_path, pdf_path, profile):
    subprocess.run([CHROME, "--headless=new", "--disable-gpu", "--no-pdf-header-footer", f"--user-data-dir={profile}",
                    f"--print-to-pdf={pdf_path}", "file://" + html_path], check=True, capture_output=True)


def page_numbers(pdf, heads):
    script = os.path.join(HERE, "find_pages.swift")
    titles = [re.sub(r"<[^>]+>", "", t) for _, t in heads]
    out = subprocess.run(["swift", script, pdf] + titles, check=True, capture_output=True, text=True).stdout
    found = json.loads(out)
    return {i: found.get(re.sub(r"<[^>]+>", "", t), "") for i, t in heads}


def main():
    args = sys.argv[1:]
    out = os.path.join(HERE, "..", "initiative-1-study-notes.pdf")
    keep = None
    if "--out" in args:
        out = args[args.index("--out") + 1]
    if "--keep" in args:
        keep = args[args.index("--keep") + 1]
    work = keep or tempfile.mkdtemp(prefix="i1-book-")
    os.makedirs(work, exist_ok=True)
    profile = os.path.join(work, "chrome-profile")
    page, heads = assemble()
    html_path = os.path.join(work, "book.html")
    open(html_path, "w").write(page)
    chrome_pdf(html_path, os.path.join(work, "pass1.pdf"), profile)
    pages = page_numbers(os.path.join(work, "pass1.pdf"), heads)   # second pass: real page numbers in the contents
    page, _ = assemble(pages)
    open(html_path, "w").write(page)
    chrome_pdf(html_path, os.path.abspath(out), profile)
    print(f"wrote {os.path.abspath(out)} (html: {html_path}); chapters on pages {pages}")


if __name__ == "__main__":
    main()
