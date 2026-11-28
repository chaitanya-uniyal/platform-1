#!/usr/bin/env python3
"""Checks the interview guide PDF.

Usage: check.py <guide.pdf>      exit 0 = both checks pass, 1 = a problem is listed

(a) No repository identifiers in the text. The list reuses the existing study book's checker (its class and file
    names) and adds method and test names, table and column names, and config keys. Only code-shaped tokens are
    compared: CamelCase with two or more humps, camelCase, snake_case, dotted keys and file names. Plain words such as
    "version" or "status" are ordinary English and are not flagged.
(b) Every number in the text also appears in the existing study book (its PDF text), docs/HANDBOOK.md or docs/data.
Technology and concept names, and structural numbers, are read from allowlist.txt.
"""
import csv
import glob
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
NOTES = os.path.join(REPO, "docs", "initiative-1-notes")
sys.path.insert(0, os.path.join(NOTES, "source"))
import check_identifiers as book  # noqa: E402  (the study book's checker: JAVA class map, NAMES of files)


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


def identifiers():
    ids = set(book.JAVA)                                                     # class names (main and test)
    ids |= {n for n in book.NAMES if "." in n}                               # file names with an extension
    for path in book.JAVA.values():                                          # declared method names
        ids |= set(re.findall(r"\b(?:void|[A-Z][\w<>\[\], ?]*|int|long|boolean|double)\s+([a-z]\w*)\s*\(",
                              open(path).read()))
    tsv = os.path.join(NOTES, "source", "data", "testcases-2026-11-28.tsv")
    ids |= {re.sub(r"\(.*", "", r["method"]) for r in csv.DictReader(open(tsv), delimiter="\t")}   # test names
    cols = os.path.join(NOTES, "source", "data", "schema-columns.tsv")
    for r in csv.reader(open(cols), delimiter="\t"):                          # table and column names
        ids |= {r[0], r[2]}
    for yml in glob.glob(os.path.join(REPO, "discount-service", "src", "main", "resources", "application*.yml")):
        stack = []
        for line in open(yml):                                               # config keys, full dotted paths
            m = re.match(r"(\s*)([\w.\-\[\]\"]+):", line)
            if not m or line.strip().startswith("#"):
                continue
            ind = len(m.group(1))
            while stack and stack[-1][0] >= ind:
                stack.pop()
            stack.append((ind, m.group(2).strip('"')))
            ids.add(".".join(k for _, k in stack))
            ids.add(m.group(2).strip('"'))
    ids.add("com.platform1.discount")
    return ids


def code_shaped(t):
    return bool(re.fullmatch(r"[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]*)+", t) or re.fullmatch(r"[a-z]+[A-Z]\w*", t)
                or "_" in t or re.fullmatch(r"[a-z][\w-]*(?:\.[a-z][\w-]*)+", t)
                or re.search(r"\.(java|sql|yml|yaml|lua|py|sh|md|xml|json|csv|txt)$", t))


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
    print(f"(a) identifiers: {len(ids)} repository identifiers known; {len(tokens)} distinct tokens in the PDF; "
          f"{len(hits)} found")
    if hits:
        problems.append("identifiers in the text: " + ", ".join(hits))
    corpus = open(os.path.join(REPO, "docs", "HANDBOOK.md")).read()
    corpus += "\n".join(open(p, errors="ignore").read() for p in glob.glob(os.path.join(REPO, "docs", "data", "*")))
    corpus += pdf_text(os.path.join(NOTES, "initiative-1-study-notes.pdf"))
    known = numbers(corpus)
    found = numbers(text)
    missing = sorted(n for n in found if n not in known and n not in ok_numbers)
    print(f"(b) numbers: {len(found)} distinct numbers in the PDF; {len(found) - len(missing)} found in the study "
          f"book, the HANDBOOK or docs/data; {len(missing)} not found")
    if missing:
        problems.append("numbers not traceable: " + ", ".join(missing))
    for p in problems:
        print("FAIL " + p)
    print("PASS" if not problems else "FAIL")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
