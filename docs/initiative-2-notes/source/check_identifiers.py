#!/usr/bin/env python3
"""Checks that every code identifier the Initiative 2 study book cites still exists in the repository.
(The Initiative 1 notes' checker, adapted: three modules, and the book's own folders are not a source.)

Usage: check_identifiers.py <book.html>      exit 0 = all found, 1 = something is missing (listed)

What is checked, from every <code> span and every diagram label in the built book:
  Class#method      the class file exists (main or test) and declares or calls that method name
  file names        (*.java, *.sql, *.yml, *.lua, *.py, *.sh, *.csv, *.json, *.txt, *.md, paths with /) exist
  config keys       dotted lower-case keys (spring.kafka..., cache.entitlement.ttl) appear in application*.yml
  identifiers       CamelCase, camelCase and snake_case tokens appear in the code, migrations, infra or docs
Values, commands, JSON and SQL fragments are split into tokens and only identifier-like tokens are checked.
"""
import glob
import html
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
SOURCES = [p for p in glob.glob(os.path.join(REPO, "**", "*"), recursive=True)
           if os.path.isfile(p) and "/initiative-1-notes/" not in p and "/initiative-2-notes/" not in p
           and "/initiative-1-interview-guide/" not in p and "/target/" not in p and "/.git/" not in p
           and "/k6/results/" not in p and p.endswith((".java", ".sql", ".yml", ".yaml", ".lua", ".py", ".sh", ".js",
                                                     ".md", ".json", ".csv", ".txt", ".xml", ".properties", "Dockerfile"))]
CORPUS = "\n".join(open(p, errors="ignore").read() for p in SOURCES)
NAMES = {f for d, _, fs in os.walk(REPO) if ".git" not in d.split(os.sep) and "target" not in d.split(os.sep) for f in fs} | \
    {os.path.basename(d) for d, _, _ in os.walk(REPO)}   # os.walk includes hidden folders such as .github
JAVA = {os.path.basename(p)[:-5]: p for m in ("discount-service", "migration-core", "migration-toolkit")
        for p in glob.glob(os.path.join(REPO, m, "src", "**", "*.java"), recursive=True)}
YAML = "\n".join(open(p).read() for m in ("discount-service", "migration-toolkit")
                 for p in glob.glob(os.path.join(REPO, m, "src", "main", "resources", "application*.yml")))
SAMPLES = "\n".join(open(p).read() for p in glob.glob(os.path.join(HERE, "samples", "*.txt")))
# the live schema snapshot (constraint and index names PostgreSQL generated) counts as a source too
SAMPLES += "\n".join(open(p).read() for p in glob.glob(os.path.join(HERE, "data", "schema-*.tsv")))
# names that come from outside the repository and are cited on purpose
EXTERNAL = {
    "tombstone_gc": "a ScyllaDB table option (DESCRIBE TABLE output), quoted from the Phase 2 experiment",
    "propagation_delay_in_seconds": "a ScyllaDB tombstone_gc setting, quoted from the Phase 2 experiment",
    "commitlog_sync": "a ScyllaDB server setting, read from the container (Phase 4 and 8)",
    "commitlog_sync_period_in_ms": "a ScyllaDB server setting, read from the container (Phase 8)",
    "gc_grace_seconds": "a CQL table option",
    "master_replid": "a field of INFO replication (Redis, Dragonfly)",
    "master_link_status": "a field of INFO replication (Redis, Dragonfly)",
    "run_id": "a field of INFO server (Redis)",
    "maxmemory_policy": "a field of INFO memory (Redis, Dragonfly)",
    "pg_trigger_depth": "a PostgreSQL function",
    "pg_terminate_backend": "a PostgreSQL function",
    "hashtextextended": "a PostgreSQL function",
}


def yaml_has(key):
    parts = key.split(".")
    return all(re.search(r"^\s*" + re.escape(p) + r":", YAML, re.M) for p in parts)


def check_token(tok):
    """None if fine (or not an identifier), else the reason it failed."""
    t = tok.lstrip("([{'\"<").rstrip(".,;:)]}'\"<>").rstrip("()")
    if not t or t.isdigit() or t in EXTERNAL:
        return None
    if "..." in t or t.startswith("/") or re.fullmatch(r"[\w.-]+/[\w./-]+:[\w.-]+", t):
        return None   # an elided path, a path outside the repo (quoted in an error message), or a docker image:tag
    if re.fullmatch(r"[A-Z]\w*#\w.*", t):
        cls, _, method = t.partition("#")
        method = re.sub(r"\(.*", "", method)
        if cls not in JAVA:
            return f"class {cls} not found"
        if method and not re.search(r"\b" + re.escape(method) + r"\b", open(JAVA[cls]).read()):
            return f"method {method} not in {cls}"
        return None
    if re.search(r"\.(java|sql|yml|lua|py|sh|csv|json|txt|md|swift|html|pdf)$", t) or ("/" in t and "." in t.split("/")[-1]):
        base = t.split("/")[-1]
        if base in NAMES or "*" in base or "<" in base or t.endswith(".pdf"):
            return None
        return f"file {t} not found"
    if re.fullmatch(r"[a-z][a-z0-9-]*(\.[a-z0-9][a-z0-9-]*){1,}", t):   # dotted config key or package/meter name
        if yaml_has(t) or t in CORPUS:
            return None
        return f"key {t} not in application*.yml or the code"
    looks = (re.fullmatch(r"[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]*)+", t) or re.fullmatch(r"[a-z]+[A-Z][A-Za-z0-9]*", t)
             or re.fullmatch(r"[a-z][a-z0-9]*(?:_[a-z0-9]+)+", t) or re.fullmatch(r"[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+", t))
    if not looks:
        return None
    if re.search(r"(?<![A-Za-z0-9_])" + re.escape(t) + r"(?![A-Za-z0-9_])", CORPUS) or t in SAMPLES:
        return None
    return f"identifier {t} not found"


def main():
    text = open(sys.argv[1]).read()
    spans = [html.unescape(re.sub(r"<[^>]+>", "", s)) for s in re.findall(r"<code>(.*?)</code>", text, re.S)]
    svg_text = [html.unescape(s) for s in re.findall(r"<text[^>]*>([^<]+)</text>", text)]
    checked, missing = 0, {}
    items = [(s, None, None) for s in spans]
    # Class#method cited in plain text too (the audit matrix quotes test names without code formatting); a
    # "#method" continuing a list ("ParityScanIT#a, #b") belongs to the class named before it
    plain = html.unescape(re.sub(r"<[^>]+>", " ", re.sub(r"<(style|svg)\b.*?</\1>", " ", text, flags=re.S)))
    for m in re.finditer(r"\b([A-Z]\w+)#(\w+)((?:,\s*#\w+)*)", plain):
        items.append((f"{m.group(1)}#{m.group(2)}", None, None))
        for extra in re.findall(r"#(\w+)", m.group(3)):
            items.append((f"{m.group(1)}#{extra}", None, None))
    # a diagram label wrapped over two lines arrives as two <text> fragments: a CamelCase name split at the line
    # break is checked joined with the neighbouring fragment ("OrderEvent" + "Listener" = OrderEventListener)
    for i, s in enumerate(svg_text):
        items.append((s, svg_text[i - 1] if i else "", svg_text[i + 1] if i + 1 < len(svg_text) else ""))
    for s, prev, nxt in items:
        toks = [t for t in re.split(r"[\s,=+|]+", s) if t]
        for k, tok in enumerate(toks):
            r = check_token(tok)
            if r and prev is not None:
                after = (re.split(r"[\s,=+|]+", nxt.strip()) or [""])[0] if k == len(toks) - 1 else ""
                before = (re.split(r"[\s,=+|]+", prev.strip()) or [""])[-1] if k == 0 else ""
                if (after and check_token(tok + after) is None) or (before and check_token(before + tok) is None):
                    r = None
            if re.search(r"[A-Za-z]", tok):
                checked += 1
            if r:
                missing.setdefault(r, set()).add(s[:70])
    print(f"checked {checked} tokens from {len(spans)} code spans, {len(items) - len(spans) - len(svg_text)} Class#method "
          f"citations in the text and {len(svg_text)} diagram labels against "
          f"{len(SOURCES)} repository files")
    if missing:
        print(f"MISSING ({len(missing)}):")
        for r, where in sorted(missing.items()):
            print(f"  {r}   (in: {sorted(where)[0]!r})")
        sys.exit(1)
    print("all cited identifiers exist in the repository")


if __name__ == "__main__":
    main()
