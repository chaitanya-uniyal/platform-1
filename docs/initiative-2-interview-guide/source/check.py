#!/usr/bin/env python3
"""Checks the Initiative 2 interview guide PDF.

Usage: check.py <guide.pdf>      exit 0 = both checks pass, 1 = a problem is listed

(a) No repository identifiers in the text. The list starts from BOTH study books' checkers (their class maps over the
    modules and their file names) and adds: declared method names, test names (both test-run snapshots), table and
    column names (both schema snapshots), config keys (every application*.yml), enum values, the switch and flag keys
    the migrations insert, the toolkit's command names, CQL table and column names, and Prometheus rule names.
    Only code-shaped tokens are compared: CamelCase with two or more humps, camelCase, snake_case, UPPER_SNAKE, dotted
    keys, hyphenated keys and file names. Plain words such as "version" or "backfill" are ordinary English.
(b) Every number in the text also appears in the Initiative 2 study book (its PDF text), docs/HANDBOOK.md or
    docs/data. Technology and concept names, and the guide's own structural numbers, are read from allowlist.txt.
"""
import csv
import glob
import importlib.util
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
BOOK1 = os.path.join(REPO, "docs", "initiative-1-notes")
BOOK2 = os.path.join(REPO, "docs", "initiative-2-notes")


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def pdf_text(path):
    return subprocess.run(["swift", os.path.join(HERE, "pdf_text.swift"), path], check=True, capture_output=True,
                          text=True).stdout


def allowlist():
    terms, numbers, section = set(), set(), None
    for line in open(os.path.join(HERE, "allowlist.txt")):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("["):
            section = line
        elif section == "[terms]":
            terms.add(line)
        elif section == "[numbers]":
            numbers.add(line.split()[0])
    return terms, numbers


def yaml_keys(path):
    keys, stack = set(), []
    for line in open(path):
        m = re.match(r"(\s*)([\w.\-\[\]\"]+):", line)
        if not m or line.strip().startswith("#"):
            continue
        ind = len(m.group(1))
        while stack and stack[-1][0] >= ind:
            stack.pop()
        stack.append((ind, m.group(2).strip('"')))
        keys.add(".".join(k for _, k in stack))
        keys.add(m.group(2).strip('"'))
    return keys


def identifiers():
    b1 = load("book1_ids", os.path.join(BOOK1, "source", "check_identifiers.py"))
    b2 = load("book2_ids", os.path.join(BOOK2, "source", "check_identifiers.py"))
    java = {**b1.JAVA, **b2.JAVA}
    ids = set(java)                                                            # class names, main and test
    ids |= {n for n in (b1.NAMES | b2.NAMES) if "." in n}                     # file names with an extension
    for path in java.values():
        src = open(path).read()
        ids |= set(re.findall(r"\b(?:void|[A-Z][\w<>\[\], ?]*|int|long|boolean|double)\s+([a-z]\w*)\s*\(", src))
        for body in re.findall(r"\benum\s+\w+\s*\{([^;}]*)", src):          # enum values
            ids |= set(re.findall(r"\b([A-Z][A-Z0-9_]+)\b", body))
    for tsv in (os.path.join(BOOK1, "source", "data", "testcases-2026-11-28.tsv"),
                os.path.join(BOOK2, "source", "data", "testcases-2026-12-03.tsv")):
        ids |= {re.sub(r"[(\[].*", "", r["method"]) for r in csv.DictReader(open(tsv), delimiter="\t")}
    for cols in (os.path.join(BOOK1, "source", "data", "schema-columns.tsv"),
                 os.path.join(BOOK2, "source", "data", "schema-columns.tsv")):
        for r in csv.reader(open(cols), delimiter="\t"):
            ids |= {r[0], r[2]}
    for yml in glob.glob(os.path.join(REPO, "*", "src", "main", "resources", "application*.yml")):
        ids |= yaml_keys(yml)
    for sql in glob.glob(os.path.join(REPO, "discount-service", "src", "main", "resources", "db", "migration", "*.sql")):
        text = open(sql).read()
        ids |= set(re.findall(r"'([a-z]+(?:-[a-z]+)+)'", text))              # switch and flag keys
        ids |= set(re.findall(r"(?:FUNCTION|TRIGGER|TABLE|INDEX)\s+(?:IF NOT EXISTS\s+)?(\w+)", text))
    for cql in glob.glob(os.path.join(REPO, "migration-core", "src", "main", "resources", "cql", "*.cql")):
        text = open(cql).read()
        ids |= set(re.findall(r"\.(\w+)\s*\(", text)) | set(re.findall(r"^\s+(\w+)\s+\w+,?$", text, re.M))
    toolkit = os.path.join(REPO, "migration-toolkit", "src", "main", "java")
    for path in glob.glob(os.path.join(toolkit, "**", "*.java"), recursive=True):
        ids |= set(re.findall(r'"([a-z]+(?:-[a-z]+)+)"', open(path).read()))   # command names
    rules = open(os.path.join(REPO, "infra", "prometheus", "rules.yml")).read()
    ids |= set(re.findall(r"(?:alert|record):\s*([\w:]+)", rules))
    ids.add("com.platform1.discount")
    return ids


def code_shaped(t):
    return bool(re.fullmatch(r"[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]*)+", t) or re.fullmatch(r"[a-z]+[A-Z]\w*", t)
                or "_" in t or re.fullmatch(r"[a-z][\w-]*(?:\.[a-z][\w-]*)+", t)
                or re.fullmatch(r"[a-z]+(?:-[a-z]+)+", t)
                or re.search(r"\.(java|sql|cql|yml|yaml|lua|py|sh|md|xml|json|csv|txt)$", t))


NUM = re.compile(r"(?<![\w.])\d[\d,]*(?:\.\d+)?(?:e-?\d+)?")


def numbers(text):
    return {n.replace(",", "").rstrip(".") for n in NUM.findall(text)}


def main():
    text = pdf_text(sys.argv[1])
    terms, ok_numbers = allowlist()
    ids = identifiers()
    problems = []
    tokens = set(re.findall(r"[A-Za-z_][\w.\-]*\w", text))
    hits = sorted(t for t in tokens if code_shaped(t) and t in ids and t not in terms)
    print(f"(a) identifiers: {len(ids)} repository identifiers known (both study books' lists + methods, tests, tables, "
          f"columns, config keys, enum values, switch keys, commands); {len(tokens)} distinct tokens in the PDF; "
          f"{len(hits)} found")
    if hits:
        problems.append("identifiers in the text: " + ", ".join(hits))
    corpus = open(os.path.join(REPO, "docs", "HANDBOOK.md")).read()
    corpus += "\n".join(open(p, errors="ignore").read() for p in glob.glob(os.path.join(REPO, "docs", "data", "*")))
    corpus += pdf_text(os.path.join(BOOK2, "initiative-2-study-notes.pdf"))
    known = numbers(corpus)
    found = numbers(text)
    missing = sorted(n for n in found if n not in known and n not in ok_numbers)
    print(f"(b) numbers: {len(found)} distinct numbers in the PDF; {len(found) - len(missing)} found in the "
          f"Initiative 2 study book, the HANDBOOK or docs/data; {len(missing)} not found")
    if missing:
        problems.append("numbers not traceable: " + ", ".join(missing))
    for p in problems:
        print("FAIL " + p)
    print("PASS" if not problems else "FAIL")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
