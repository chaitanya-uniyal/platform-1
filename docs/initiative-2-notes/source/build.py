#!/usr/bin/env python3
"""Builds the Initiative 2 study book: chapters/*.html + facts extracted from the repo -> book.html -> PDF (Chrome).

    python3 build.py [--out <pdf>] [--keep <dir>]

The toolchain of docs/initiative-1-notes (standard library + Google Chrome + swift), extended to three modules.
Every class, method, table, column, config key and test name in the book comes from git (the commit range of
Initiative 2: BASE..END), the migrations, the data snapshots in data/, the captured command outputs in samples/ or
docs/HANDBOOK.md. Chapters reference them only through markers:
  {{classes}} {{migrations}} {{schema}} {{triggers}} {{guard_messages}} {{config:service}} {{config:toolkit}}
  {{cql}} {{tests}} {{test_totals}} {{matrix}} {{matrix_summary}} {{partial}} {{glossary}} {{open_issues}}
  {{unverified}} {{wrong_assumptions}} {{sample:<name>}} {{body:<TestClass>#<method>}} {{result:<TestClass>#<method>}}
  {{diagram:<name>}} {{chart:<name>}} {{table:<name>}} {{toc}}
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
BASE = "17cf649"    # the last commit before Initiative 2 (c6dbde0 "build: add the migration-toolkit module" is the first)
END = "e7c5ce7"     # the state this book describes: the Initiative 2 completion audit
MODULES = ["discount-service", "migration-core", "migration-toolkit"]
PKG_ROOT = "src/main/java/com/platform1/discount/"
TEST_ROOT = "src/test/java/com/platform1/discount/"
DATA = os.path.join(HERE, "data")
RUN_DATE = "2026-12-03"
CHROME = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
sys.path.insert(0, HERE)
import charts  # noqa: E402
import diagrams  # noqa: E402
import tables  # noqa: E402

E = html.escape


def table(headers, rows, cls="", widths=None):
    cols = "" if not widths else "<colgroup>" + "".join(f'<col style="width:{w}%">' for w in widths) + "</colgroup>"
    head = "".join(f"<th>{h}</th>" for h in headers)
    body = "".join("<tr>" + "".join(f"<td>{c}</td>" for c in r) + "</tr>" for r in rows)
    return f'<table class="{cls}">{cols}<thead><tr>{head}</tr></thead><tbody>{body}</tbody></table>'


def code(s):
    return f"<code>{E(s)}</code>"


# ----------------------------------------------------------------------------------------------- git
def git(*args):
    return subprocess.run(["git", "-C", REPO] + list(args), check=True, capture_output=True, text=True).stdout


def show(path, rev=END):
    return git("show", f"{rev}:{path}")


def changed(pathspec):
    """[(status A|M, path)] between BASE and END."""
    out = []
    for line in git("diff", "--name-status", BASE, END, "--", pathspec).splitlines():
        status, path = line.split("\t")[0][0], line.split("\t")[-1]
        out.append((status, path))
    return out


def commits_touching(path):
    """Subjects of the commits in BASE..END that touched the file, oldest first."""
    return [l for l in git("log", "--reverse", "--format=%h %s", f"{BASE}..{END}", "--", path).splitlines() if l]


def scope_of(subject):
    m = re.match(r"\w+ (\w+)(?:\(([\w-]+)\))?!?:", subject)
    return (m.group(1) + (f"({m.group(2)})" if m.group(2) else "")) if m else subject.split(" ")[1]


# ----------------------------------------------------------------------------------------------- code extraction
def first_sentence(text, limit=175):
    params = re.findall(r"@param\s+(\w+)", text)
    text = text.split("@param")[0].strip()
    if not text:
        return "Settings: " + ", ".join(params) if params else ""
    m = re.search(r"^(.*?[.!?])(\s|$)", text, re.S)
    sentence = (m.group(1) if m else text).strip()
    if len(sentence) > limit:
        sentence = sentence[:limit].rsplit(" ", 1)[0] + " ..."
    return sentence


def javadoc(src, name, kinds=r"class|record|interface|enum|@interface"):
    dm = re.search(r"/\*\*(.*?)\*/\s*(?:@[\w.]+(?:\((?:[^()]|\([^)]*\))*\))?\s*)*(?:public\s+|protected\s+)?"
                   r"(?:static\s+)?(?:final\s+|abstract\s+|sealed\s+)*(?:" + kinds + r")\s+" + name + r"\b", src, re.S)
    if not dm:
        return ""
    text = re.sub(r"(^|\n)\s*\*\s?", " ", dm.group(1))   # comment stars at line starts only (keep backfill.*)
    text = re.sub(r"\{@(?:code|link|linkplain)\s+([^}]*)\}", r"\1", text)
    text = re.sub(r"<[^>]+>", "", text).strip()
    return first_sentence(text, 130)


def java_kind(src, name):
    m = re.search(r"(?:public\s+)?(?:final\s+|abstract\s+|sealed\s+)*(class|record|interface|enum|@interface)\s+" + name + r"\b", src)
    return m.group(1) if m else "class"


def main_types():
    """[(module, package, name, kind, status, doc, path)] for every main class added or changed in Initiative 2."""
    out = []
    for module in MODULES:
        for status, path in changed(f"{module}/{PKG_ROOT}"):
            if not path.endswith(".java"):
                continue
            src = show(path)
            name = os.path.basename(path)[:-5]
            pkg = os.path.dirname(path.split(PKG_ROOT)[1]).replace("/", ".") or "(root)"
            out.append((module, pkg, name, java_kind(src, name), status, javadoc(src, name), path))
    return out


def class_map(module):
    rows, last = [], None
    for mod, pkg, name, kind, status, doc, path in main_types():
        if mod != module:
            continue
        subjects = commits_touching(path)
        if status == "A":
            origin = f'<span class="tag new">new</span> {E(scope_of(subjects[0]))}' if subjects else '<span class="tag new">new</span>'
        else:
            origin = '<span class="tag chg">changed</span> ' + ", ".join(sorted({E(scope_of(x)) for x in subjects}))
        rows.append([E(pkg) if pkg != last else "", code(name) + f' <span class="muted">{kind}</span>', origin,
                     E(doc) or "<span class=muted>(no Javadoc)</span>"])
        last = pkg
    return table(["Package", "Type", "New / changed (commit scope)", "What it does (first sentence of its Javadoc)"],
                 rows, "small classes", [11, 24, 17, 48])


def class_counts():
    t = main_types()
    per = {m: (sum(1 for r in t if r[0] == m and r[4] == "A"), sum(1 for r in t if r[0] == m and r[4] == "M")) for m in MODULES}
    return ", ".join(f"{code(m)} {a} new / {c} changed" for m, (a, c) in per.items())


FLYWAY = "discount-service/src/main/resources/db/migration/"


def flyway_files():
    files = sorted((p for s, p in changed(FLYWAY) if p.endswith(".sql")),
                   key=lambda p: int(re.search(r"/V(\d+)__", p).group(1)))
    return files


def sql_summary(sql):
    created = re.findall(r"CREATE TABLE (?:IF NOT EXISTS )?(\w+)", sql, re.I)
    indexes = re.findall(r"CREATE (?:UNIQUE )?INDEX (?:CONCURRENTLY )?(?:IF NOT EXISTS )?(\w+)", sql, re.I)
    funcs = sorted(set(re.findall(r"CREATE (?:OR REPLACE )?FUNCTION (\w+)", sql, re.I)))
    triggers = re.findall(r"CREATE TRIGGER (\w+)", sql, re.I)
    rows = re.findall(r"INSERT INTO (?:migration_settings|feature_flags)\s*\([^)]*\)\s*VALUES\s*(.*?);", sql, re.I | re.S)
    keys = []
    for r in rows:
        keys += re.findall(r"\('([\w-]+)'", r)
    altered = sorted(set(re.findall(r"ALTER TABLE (\w+)", sql, re.I)))
    return created, indexes, funcs, triggers, keys, altered


def migrations():
    rows = []
    for path in flyway_files():
        created, indexes, funcs, triggers, keys, altered = sql_summary(show(path))
        what = []
        if created:
            what.append("tables " + ", ".join(code(t) for t in created))
        if indexes:
            what.append("indexes " + ", ".join(code(i) for i in indexes))
        if keys:
            what.append("rows " + ", ".join(code(k) for k in keys))
        if altered:
            what.append("checks on " + ", ".join(code(a) for a in altered))
        if funcs:
            what.append("functions " + ", ".join(code(f) for f in funcs))
        rows.append([code(os.path.basename(path)), "<br>".join(what), str(len(triggers)), E(scope_of(commits_touching(path)[0]))])
    for path in sorted(p for s, p in changed("migration-core/src/main/resources/cql/")):
        cql = show(path)
        created = re.findall(r"CREATE TABLE (?:IF NOT EXISTS )?\$\{keyspace\}\.(\w+)", cql)
        altered = re.findall(r"ALTER TABLE \$\{keyspace\}\.(\w+) ADD \(([^)]*)\)", cql)
        what = ("table " + ", ".join(code(t) for t in created)) if created else \
            "; ".join(f"{code(t)} + columns {code(c)}" for t, c in altered)
        rows.append([code(os.path.basename(path)), what, "-", E(scope_of(commits_touching(path)[0]))])
    return table(["Migration", "What it adds", "Triggers", "Commit"], rows, "small", [26, 56, 7, 11])


def created_in():
    m = {}
    for path in sorted(glob.glob(os.path.join(REPO, FLYWAY, "V*.sql")), key=lambda p: int(re.search(r"/V(\d+)__", p).group(1))):
        for t in re.findall(r"CREATE TABLE (?:IF NOT EXISTS )?(\w+)", open(path).read(), re.I):
            m.setdefault(t, os.path.basename(path).split("__")[0])
    return m


def tsv(name):
    return list(csv.reader(open(os.path.join(DATA, name)), delimiter="\t"))


def i2_tables():
    where = created_in()
    new = sorted(t for t, v in where.items() if int(v[1:]) >= 8)
    changed_tables = set()
    for path in flyway_files():
        sql = show(path)
        changed_tables |= set(re.findall(r"(?:CREATE (?:UNIQUE )?INDEX (?:CONCURRENTLY )?(?:IF NOT EXISTS )?\w+ ON|"
                                         r"CREATE TRIGGER \w+ (?:BEFORE|AFTER)[\w\s]*? ON|ALTER TABLE|INSERT INTO)\s+(\w+)", sql, re.I))
    return new, sorted(changed_tables - set(new))


def schema():
    cols, cons, idx = tsv("schema-columns.tsv"), tsv("schema-constraints.tsv"), tsv("schema-indexes.tsv")
    trig = tsv("schema-triggers.tsv")
    where = created_in()
    new, chg = i2_tables()
    out = []
    for t in new:
        rows = [[code(c[2]), E(c[3]), "" if c[4] == "YES" else "NOT NULL", E(c[5][:46])] for c in cols if c[0] == t]
        cs = "<br>".join(f"{code(c[1])}: {E(c[2][:320])}" for c in cons if c[0] == t)
        ix = "<br>".join(code(i[1]) for i in idx if i[0] == t)
        tg = ", ".join(code(x[1]) for x in trig if x[0] == t)
        out.append(f'<div class="keep"><h4>{code(t)} <span class="muted">(new, Flyway {where.get(t, "?")})</span></h4>'
                   + table(["Column", "Type", "Null", "Default"], rows, "small schema", [30, 27, 15, 28])
                   + f'<p class="tiny"><b>Keys and checks:</b> {cs or "-"}<br><b>Indexes:</b> {ix or "-"}'
                   + f'<br><b>Triggers:</b> {tg or "-"}</p></div>')
    rows = []
    for t in chg:
        ix = [i for i in idx if i[0] == t and any(i[1] in show(p) for p in flyway_files())]
        tg = [x for x in trig if x[0] == t and any(x[2] in show(p) for p in flyway_files())]
        what = []
        if ix:
            what.append("index " + "; ".join(code(i[2].split(" ON public.")[0].replace("CREATE INDEX ", "") + " ON " + i[2].split(" USING btree ")[-1]) for i in ix))
        if tg:
            what.append("triggers " + ", ".join(code(x[1]) for x in tg))
        rows.append([code(t), where.get(t, "?"), "<br>".join(what) or "seed rows (below)"])
    return '<div class="two">' + "".join(out) + "</div>" + "<h3>Existing tables Initiative 2 changed</h3>" + \
        table(["Table", "Created in", "Added in Initiative 2"], rows, "small", [20, 10, 70])


def triggers():
    trig = tsv("schema-triggers.tsv")
    files = flyway_files()
    rows = []
    for t, name, func, definition in trig:
        defined = [os.path.basename(p).split("__")[0] for p in files if re.search(r"FUNCTION " + func + r"\(", show(p))]
        if not defined:
            continue
        m = re.match(r"CREATE TRIGGER \w+ (BEFORE|AFTER) (.*?) ON public\.\w+ (FOR EACH (?:ROW|STATEMENT))", definition)
        when = f"{m.group(1)} {m.group(2)}, {m.group(3).replace('FOR EACH ', 'per ').lower()}" if m else E(definition[:60])
        rows.append([code(t), code(name), E(when), code(func), ", ".join(defined)])
    return table(["Table", "Trigger", "Fires", "Function", "Function defined in"], rows, "small", [17, 27, 23, 22, 11])


def guard_messages():
    """The refusal messages of every guard function, from the latest migration that defines it (format strings)."""
    latest = {}
    for path in flyway_files():
        sql = show(path)
        for m in re.finditer(r"CREATE (?:OR REPLACE )?FUNCTION (\w+)\(\).*?\$\$(.*?)\$\$", sql, re.S):
            latest[m.group(1)] = (os.path.basename(path).split("__")[0], m.group(2))
    rows = []
    for func, (ver, body_) in sorted(latest.items(), key=lambda x: int(x[1][0][1:])):
        msgs = re.findall(r"RAISE EXCEPTION '((?:[^']|'')*)'", body_)
        if not msgs:
            continue
        rows.append([code(func), ver, "<br>".join(E(re.sub(r"\s+", " ", x.replace("''", "'"))) for x in msgs)])
    return table(["Guard function", "Latest in", "Refusal messages (% = a value filled in)"], rows, "small", [21, 8, 71])


def cql():
    out = []
    for path in sorted(p for s, p in changed("migration-core/src/main/resources/cql/")):
        out.append(f'<p class="caption">{code(path)}</p><pre class="code">{E(show(path).strip())}</pre>')
    return "".join(out)


def yaml_flat(text):
    out, stack = [], []
    for line in text.splitlines():
        if not line.strip() or line.strip().startswith("#") or line.strip().startswith("- "):
            continue
        indent = len(line) - len(line.lstrip(" "))
        m = re.match(r"\s*([\"'\[\]\w.\-]+):\s*(.*)$", line)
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


def config(which):
    if which == "service":
        path = "discount-service/src/main/resources/application.yml"
        before = {k: v for k, v, _ in yaml_flat(show(path, BASE))}
        rows = [[code(k), code(v), E(c), "new" if k not in before else "changed"]
                for k, v, c in yaml_flat(show(path)) if before.get(k) != v]
        return table(["Property (discount-service application.yml)", "Value", "Why (the comment in the file)", ""],
                     rows, "small cfg", [33, 17, 42, 8])
    path = "migration-toolkit/src/main/resources/application.yml"
    flat = yaml_flat(show(path))
    infra = [k for k, _, _ in flat if k.startswith(("spring.", "logging.", "management."))]
    rows = [[code(k), code(v), E(c)] for k, v, c in flat if k not in infra]
    return table(["Property (migration-toolkit application.yml, all new)", "Value", "Why (the comment in the file)"],
                 rows, "small cfg", [36, 18, 46]) + \
        f'<p class="tiny">Plus {len(infra)} Spring Boot infrastructure keys (datasource, Cassandra contact point, logging, ' \
        f'management) in the same file: {", ".join(code(k) for k in infra)}.</p>'


# ----------------------------------------------------------------------------------------------- tests
def test_files():
    """{class name: (module, status, path)} for every test source added or changed in Initiative 2."""
    out = {}
    for module in MODULES:
        for status, path in changed(f"{module}/{TEST_ROOT}"):
            if path.endswith(".java"):
                out[os.path.basename(path)[:-5]] = (module, status, path)
    return out


def testcases():
    return list(csv.DictReader(open(os.path.join(DATA, f"testcases-{RUN_DATE}.tsv")), delimiter="\t"))


# What each test class proves, in one line, written from its test method names (listed next to it), for the classes
# whose Javadoc is missing; used only where the class has no Javadoc sentence.
PROVES = {
    "BudgetPropertiesTest": "Budget settings: defaults, and the in-flight TTL must be at least twice the redemption timeout",
    "RedisBudgetGuardTest": "The Redis guard reads the eviction policy and the server identity on Redis and on Dragonfly",
    "RedisBudgetLedgerIT": "The Lua ledger: caps, races, release, fencing, rebuild, and in-flight reservations at reload",
    "CacheTiersTest": "Read routing between cache tiers: only a written tier is read; between two, the hash bucket decides",
    "EntitlementCacheIT": "Real Redis: cache-aside fill, negative sentinel, jittered TTLs, single-flight, one namespace per store",
    "EventsPropertiesTest": "Event settings: dedupe retention must outlive the topic's retention",
    "ProcessedEventsJanitorIT": "The dedupe table is purged only after a retention longer than the topic's",
    "ReadCutoverTest": "Routing by strategy then hash bucket; fallback to PostgreSQL unless NEW_ONLY; per-store timers",
    "StoreShadowTest": "Shadow reads: compared with RowComparison, rechecked, never fail or slow the request",
    "WriteStrategyTest": "The four strategies: which stores are written and which one is the source of truth",
    "EntitlementTest": "The ADR 0001 rules, and updatedAt truncated to microseconds before either store converts it",
    "CircuitBreakerTest": "The order-service circuit breaker: opens after failures, half-opens, closes",
    "ShadowComparatorTest": "Initiative 1 shadow comparisons, now on the shared ShadowPool; lag told apart by a recheck",
    "RepeatTiersTest": "One copy of the tier thresholds, shared by the service and the toolkit",
    "RowComparisonTest": "Every class of difference, at CQL precision",
    "CqlMigrationTest": "CQL migration files: names, checksums, idempotent statements only, ADD columns parsed",
    "CqlMigratorIT": "Real ScyllaDB: applied once, edited/missing/out-of-order refused, half-applied re-run safely",
    "ScyllaEntitlementStoreIT": "Real ScyllaDB: write timestamp = version makes order, replays and races harmless",
    "CommandRunnerTest": "One command per start, usage errors, exit codes",
    "BackfillJobIT": "Real stores: keyset pages, exact counts, crash between write and checkpoint, fencing, retries, safe point",
    "BackfillSettingsTest": "Backfill settings are validated (page size, rate, durability window)",
    "RateLimiterTest": "The token bucket holds its rate and its burst",
    "OpenLoopRunnerTest": "The benchmark's open model: latency from the scheduled start, saturation counted after warm-up",
    "DecommissionUnitTest": "Decommission settings, SQLSTATE 23514 translated to a refusal, exit codes",
    "MetricsEndpointTest": "The toolkit's /metrics endpoint: Prometheus text, off without a registry, port in use",
    "ParityPropertiesTest": "Parity settings are validated",
    "ScyllaPropertiesTest": "ScyllaDB settings are validated",
    "EntitlementSeederIT": "Real PostgreSQL: COPY in one transaction, refuse or replace, advisory lock, the skew in the table",
    "SyntheticPopulationTest": "The Zipf model: IDs are a permutation, totals and shares match the formula, rows recomputable alone",
    "LoadMetricsIT": "The series needed to find a load bottleneck are exported, Initiative 2 series included",
    "BudgetThroughputExperiment": "Experiment (Initiative 1), changed for the sweep's ledger",
}


def humanize(method):
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])", " ", re.sub(r"\(.*", "", method)).lower()


def tests():
    files = test_files()
    tc = testcases()
    by = {}
    for r in tc:
        cls = r["class"].split(".")[-1]
        if cls in files:
            by.setdefault(cls, []).append(r)
    rows = []
    order = {"migration-core": 0, "discount-service": 1, "migration-toolkit": 2}
    for cls, cases in sorted(by.items(), key=lambda x: (order[files[x[0]][0]], x[1][0]["type"] != "unit", x[0])):
        module, status, path = files[cls]
        uniq = []
        for r in cases:
            base_ = re.sub(r"\(.*|\[.*", "", r["method"])
            if base_ not in uniq:
                uniq.append(base_)
        proves = javadoc(show(path), cls, "class") or PROVES.get(cls, "")
        kind = "IT" if cases[0]["type"] == "integration" else "unit"
        mark = "" if status == "A" else ' <span class="tag chg">changed</span>'
        rows.append([code(cls) + mark, kind, str(len(cases)), E(proves) or "<span class=muted>(see methods)</span>",
                     " · ".join(code(m) for m in uniq)])
    return table(["Test class (core, service, toolkit)", "Type", "N", "What it proves",
                  "Test methods (exact names; read as input → expected)"], rows, "small tests", [17, 5, 4, 24, 50])


def experiments_not_in_verify():
    rows = []
    for cls, (module, status, path) in sorted(test_files().items()):
        if cls.endswith("Experiment"):
            src = show(path)
            methods = re.findall(r"@Test\s+(?:@\w+(?:\([^)]*\))?\s*)*void\s+(\w+)", src)
            rows.append([code(cls), code(module), E(javadoc(src, cls, "class") or PROVES.get(cls, "")),
                         "<br>".join(code(m) for m in methods)])
    return table(["Experiment (run by name)", "Module", "What it shows", "Methods"], rows, "small", [20, 14, 38, 28])


def test_totals():
    v = open(os.path.join(DATA, f"verify-{RUN_DATE}.txt")).read().strip()
    return f'<pre class="out">{E(v)}</pre>'


def body(ref):
    cls, method = ref.split("#")
    path = test_files()[cls][2]
    src = show(path)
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
    lines_ = src[start + 1:j + 1].split("\n")
    pad = min(len(l) - len(l.lstrip()) for l in lines_ if l.strip())
    return f'<pre class="code">{E(chr(10).join(l[pad:] for l in lines_))}</pre><p class="caption">{code(path)}</p>'


def result(ref):
    cls, _, method = ref.partition("#")
    lines_ = [l.strip() for l in open(os.path.join(DATA, f"verify-classes-{RUN_DATE}.txt")) if l.strip().endswith("." + cls)]
    cases = [r for r in testcases() if r["class"].endswith("." + cls) and (not method or re.sub(r"\(.*", "", r["method"]) == method)]
    if not cases:
        raise SystemExit(f"build.py: no result for {ref}")
    text = "\n".join(lines_ + [f"  {r['method']}: {r['status']} in {r['seconds']} s" for r in cases])
    return f'<pre class="out">$ mvn -B clean verify   (commit {END}, {RUN_DATE}; reports of that run)\n{E(text)}</pre>'


# ----------------------------------------------------------------------------------------------- samples
def layout_json(raw):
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


def sample(name, maxlines=34):
    text = open(os.path.join(HERE, "samples", name + ".txt")).read().rstrip()
    lines_ = text.split("\n")
    out = []
    for l in lines_:
        if re.match(r"(Date|Transfer-Encoding|Connection|Vary|Keep-Alive): ", l):
            continue   # transport noise; status, Content-Type and correlation headers stay
        if l.startswith("# captured"):
            when = l
            continue
        if l.startswith("# "):
            continue   # the description is the text around the sample
        if re.match(r"INFO (MigrationToolkitApplication|MetricsEndpoint|CommandRunner): ", l):
            continue   # Spring Boot start-up, the metrics port and the runner's exit line (the exit code follows)
        l = l.replace("http://127.0.0.1:28080", "localhost:28080")
        if l.startswith("{") and l.endswith("}"):
            l = layout_json(l)
        out.append(l)
    if len(out) > maxlines:
        out = out[:maxlines] + [f"... ({len(out) - maxlines} more lines in samples/{name}.txt)"]
    return f'<pre class="out">{E(chr(10).join(out))}</pre>'


def sample_date():
    files = glob.glob(os.path.join(HERE, "samples", "*.txt"))
    stamps = sorted(re.search(r"# captured (\S+ \S+)", open(f).read()).group(1) for f in files)
    return f"{stamps[0]}-{stamps[-1][11:]}" if stamps else "[TBD]"


# ----------------------------------------------------------------------------------------------- HANDBOOK
HANDBOOK = os.path.join(REPO, "docs", "HANDBOOK.md")


def handbook_text(rev=END):
    return show("docs/HANDBOOK.md", rev)


def inline(s):
    s = E(s)
    s = re.sub(r"`([^`]+)`", lambda m: f"<code>{m.group(1)}</code>", s)
    s = re.sub(r"\*\*([^*]+)\*\*", r"<b>\1</b>", s)
    s = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", r"\1", s)
    return s


def md_table(text):
    rows = []
    for line in text.strip().split("\n"):
        if not line.startswith("|") or re.fullmatch(r"\|[-:| ]+\|?\s*", line):
            continue   # not a row, or the |---|---| separator
        cells = [c.strip().replace("\x00", "|") for c in line.replace("\\|", "\x00").strip().strip("|").split(" | ")]
        if not all(re.fullmatch(r":?-{3,}:?", c) for c in cells):
            rows.append(cells)
    return rows


def i2_sections():
    text = handbook_text()
    parts = re.split(r"^## (Initiative 2, Phase \d+: .*|Initiative 2 completion audit)$", text, flags=re.M)
    out = []
    for k in range(1, len(parts), 2):
        content = parts[k + 1].split("\n---")[0]
        subs = dict(re.findall(r"^### (.+?)\n(.*?)(?=^### |\Z)", content, re.S | re.M))
        subs["_all"] = content
        out.append((parts[k].replace("Initiative 2, ", ""), subs))
    return out


def status():
    """The HANDBOOK status rows of Initiative 2 (Start here), as they were at END."""
    text = handbook_text()
    sec = text.split("**Status**", 1)[1].split("\n\n", 1)[0]
    rows = [r for r in md_table(sec) if r[0].startswith(("I2", "Open-issue sweep"))]
    return table(["Phase (docs/PLAN.md)", "Status and headline result", "Tests at the end of the phase (unit / integration)"],
                 [[inline(c) for c in r[:3]] for r in rows], "small", [17, 50, 33])


def wrong_assumptions():
    """Every 'Assumed | What was true' row of the Initiative 2 phases (the Phase 8 list is numbered, not a table)."""
    out = []
    for title, subs in i2_sections():
        body_ = subs.get("Wrong assumptions and what actually happened", "")
        rows = md_table(body_)
        if rows and rows[0][0].startswith("Assumed"):
            items = [[inline(r[0]), inline(" ".join(r[1:]))] for r in rows[1:] if len(r) >= 2]
        else:
            items = []
            for m in re.finditer(r"^\d+\. \*\*(.+?)\*\*(.*?)(?=^\d+\. |\Z)", body_, re.S | re.M):
                rest = re.sub(r"\s+", " ", m.group(2)).strip(" .")
                items.append([inline(m.group(1).strip('"“”')), inline(rest)])
        if items:
            out.append(f'<h3>{E(title)}</h3>' + table(["Assumed", "What was true"], items, "small", [36, 64]))
    return "".join(out)


def audit_rows():
    text = handbook_text()
    sec = text.split("## Initiative 2 completion audit", 1)[1].split("\n## ", 1)[0]
    trace = sec.split("### Traceability matrix", 1)[1].split("\n### ", 1)[0]
    return md_table(trace)[1:], sec


def matrix():
    rows = []
    for line, req, impl, tst, ev, st in (r[:6] for r in audit_rows()[0]):
        s = re.sub(r"\*\*", "", st)
        status = s.split(":")[0].split(" (")[0].strip()
        cls = {"VERIFIED": "ok", "PARTIAL": "part", "UNVERIFIED": "unv", "MISSING": "miss"}[status]
        rest = s[len(status):].strip(" :")
        rows.append([E(line), inline(req), inline(impl), inline(tst), E(ev),
                     f'<span class="st {cls}">{status}</span>' + (f"<br><span class=muted>{inline(rest)}</span>" if rest else "")])
    return table(["Plan line", "Requirement", "Implemented in", "Proved by", "Ev.", "Status"], rows, "small matrix",
                 [6, 21, 21, 29, 5, 18])


def matrix_summary():
    c = {}
    for r in audit_rows()[0]:
        s = re.sub(r"\*\*", "", r[5]).split(":")[0].split(" (")[0].strip()
        c[s] = c.get(s, 0) + 1
    return ", ".join(f"<b>{v}</b> {k}" for k, v in sorted(c.items(), key=lambda x: -x[1])) + f" of {sum(c.values())} plan requirements"


def partial():
    sec = audit_rows()[1]
    part = sec.split("**PARTIAL, with the decision:**", 1)[1]
    rows = md_table(part)
    return table([inline(h) for h in rows[0]], [[inline(c) for c in r] for r in rows[1:]], "small", [24, 12, 64])


def glossary_rows(rev):
    text = handbook_text(rev)
    sec = text.split("\n## Glossary", 1)[1].split("\n## ", 1)[0]
    return {r[0]: " | ".join(r[1:]) for r in md_table(sec)[1:] if len(r) >= 2}


def glossary():
    now, before = glossary_rows(END), glossary_rows(BASE)
    rows = [[f"<b>{inline(k)}</b>", inline(v)] for k, v in sorted(now.items(), key=lambda x: x[0].strip("`").lower())
            if k not in before]
    return table(["Term (new in Initiative 2)", "Meaning"], rows, "small gloss", [24, 76])


def open_issues():
    text = handbook_text()
    sec = text.split("\n## Open issues and technical debt", 1)[1]
    rows = md_table(sec)[1:]
    keep = [r for r in rows if re.search(r"I2|completion audit|Initiative 2|Sweep", r[2]) or "Initiative 2" in r[1]]
    return table(["Issue", "Impact / state", "Where"], [[inline(c) for c in r[:3]] for r in keep], "small", [30, 56, 14])


def unverified():
    """Every sentence of the Initiative 2 phase sections that carries [UNVERIFIED], with its phase."""
    out, seen = [], set()
    for title, subs in i2_sections():
        text = re.sub(r"\s+", " ", subs["_all"])
        for m in re.finditer(r"[^.|\n]*\[UNVERIFIED\][^.|]*", text):
            s = m.group(0).strip(" -*|")
            key = s[:60]
            if key in seen:
                continue
            seen.add(key)
            out.append([E(title.split(":")[0]), inline(s)])
    return table(["Where", "Statement marked [UNVERIFIED]"], out, "small", [14, 86])


# ----------------------------------------------------------------------------------------------- assembly
DIAGRAM_CAPTIONS = {
    "components": "Components as built. Blue: Initiative 1 code (changed where marked); green outline: new in "
                  "Initiative 2; cylinders: data stores (ScyllaDB and Dragonfly are new); purple: infrastructure.",
    "read_write": "Reads and writes stay separate: the read path only routes (which store, which cache tier); "
                  "the write path decides where a write goes (the strategy row) and owes the rest through the outbox.",
    "program_flow": "End-to-end flow. Orange outline: Initiative 1 code that Initiative 2 changed (the consumer's write, the "
                    "cache's tier and loader, Flyway); green: new; blue and purple: unchanged Initiative 1.",
    "phases": "The migration as a state machine of two switches. Every arrow is one SQL statement; the database "
              "refuses the ones not drawn (V12-V15 guards).",
    "seq_event": "Sequence: an order event under each write strategy, with its failure branches.",
    "seq_read": "Sequence: evaluate with the read cutover: routing above the cache, fallback, timeout, 503, shadow.",
    "seq_backfill": "Sequence: the backfill loop, a store crash, the safe point and a second owner (fencing).",
    "seq_parity": "Sequence: the full parity scan (two passes) and the recheck that separates transients from mismatches.",
    "write_skew": "Concurrency: two guarded changes at once. FOR SHARE on the other row makes the second wait and re-check.",
    "cache_move": "The cache move: replica warm-up, dual fills under BOTH, reads by hash, rollback, DRAGONFLY_ONLY.",
    "decommission": "Plan steps 7 and 8: the flip with a safety window, the decommission and the ways back.",
}


def assemble(toc_pages=None):
    chapters = sorted(glob.glob(os.path.join(HERE, "chapters", "*.html")))
    text = "\n".join(open(p).read() for p in chapters)
    chart_set = charts.all_charts(os.path.join(REPO, "docs", "data"), os.path.join(REPO, "docs", "initiative-1-notes", "source", "data"))
    fig = [0]

    def figure(svg, caption):
        fig[0] += 1
        return f'<figure class="keep">{svg}<figcaption>Figure {fig[0]}. {E(caption)}</figcaption></figure>'

    def repl(m):
        k = m.group(1)
        head, _, arg = k.partition(":")
        if head == "diagram":
            return figure(diagrams.render(arg), DIAGRAM_CAPTIONS.get(arg, arg))
        if head == "chart":
            svg, cap = chart_set[arg]
            return figure(svg, cap)
        if head == "table":
            return tables.render(arg, os.path.join(REPO, "docs", "data"))
        if head == "sample":
            return sample(arg)
        if head == "body":
            return body(arg)
        if head == "result":
            return result(arg)
        if head == "config":
            return config(arg)
        if head == "classes":
            return class_map(arg)
        if k == "toc":
            return "{{toc}}"
        return {"migrations": migrations, "schema": schema, "triggers": triggers, "guard_messages": guard_messages,
                "cql": cql, "tests": tests, "test_totals": test_totals, "matrix": matrix, "matrix_summary": matrix_summary,
                "partial": partial, "glossary": glossary, "open_issues": open_issues, "unverified": unverified,
                "wrong_assumptions": wrong_assumptions, "class_counts": class_counts, "sample_date": sample_date,
                "experiments": experiments_not_in_verify, "status": status}[k]()
    text = re.sub(r"\{\{([\w:#.\-]+)\}\}", repl, text)
    heads = [h for h in re.findall(r'<h1 id="(c\d+)">(.*?)</h1>', text) if h[0] != "c0"]
    items = "".join(f'<li><a href="#{i}">{t}</a><span class="pg">{(toc_pages or {}).get(i, "")}</span></li>' for i, t in heads)
    text = text.replace("{{toc}}", f'<ol class="toc">{items}</ol>')
    css = open(os.path.join(HERE, "style.css")).read()
    return f'<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Initiative 2 study notes</title>' \
           f'<style>{css}</style></head><body>{text}</body></html>', heads


def chrome_pdf(html_path, pdf_path, profile):
    subprocess.run([CHROME, "--headless=new", "--disable-gpu", "--no-pdf-header-footer", f"--user-data-dir={profile}",
                    f"--print-to-pdf={pdf_path}", "file://" + html_path], check=True, capture_output=True)


def page_numbers(pdf, heads):
    titles = [re.sub(r"<[^>]+>", "", t) for _, t in heads]
    out = subprocess.run(["swift", os.path.join(HERE, "find_pages.swift"), pdf] + titles, check=True,
                         capture_output=True, text=True).stdout
    found = json.loads(out)
    return {i: found.get(re.sub(r"<[^>]+>", "", t), "") for i, t in heads}


def main():
    args = sys.argv[1:]
    out = os.path.join(HERE, "..", "initiative-2-study-notes.pdf")
    keep = None
    if "--out" in args:
        out = args[args.index("--out") + 1]
    if "--keep" in args:
        keep = args[args.index("--keep") + 1]
    work = keep or tempfile.mkdtemp(prefix="i2-book-")
    os.makedirs(work, exist_ok=True)
    profile = os.path.join(work, "chrome-profile")
    page, heads = assemble()
    html_path = os.path.join(work, "book.html")
    open(html_path, "w").write(page)
    chrome_pdf(html_path, os.path.join(work, "pass1.pdf"), profile)
    pages = page_numbers(os.path.join(work, "pass1.pdf"), heads)
    page, _ = assemble(pages)
    open(html_path, "w").write(page)
    chrome_pdf(html_path, os.path.abspath(out), profile)
    print(f"wrote {os.path.abspath(out)} (html: {html_path}); chapters on pages {pages}")


if __name__ == "__main__":
    main()
