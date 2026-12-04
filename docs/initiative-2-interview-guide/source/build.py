#!/usr/bin/env python3
"""Builds the Initiative 2 interview guide: chapters/*.html + diagrams -> book.html -> PDF (Google Chrome).

    python3 build.py --out <pdf> --keep <work-dir>

Markers in chapters: {{diagram:<name>}} (source/diagrams.py) and {{toc}}. A second pass puts real page numbers in the
contents (swift + PDFKit find each chapter title). Standard library only.
"""
import glob
import html
import json
import os
import re
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
CHROME = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
sys.path.insert(0, HERE)
import diagrams  # noqa: E402


def assemble(pages=None):
    text = "\n".join(open(p).read() for p in sorted(glob.glob(os.path.join(HERE, "chapters", "*.html"))))
    n = [0]

    def repl(m):
        kind, _, name = m.group(1).partition(":")
        if kind == "diagram":
            n[0] += 1
            cap = diagrams.CAPTIONS.get(name, "")
            return (f'<figure class="keep">{diagrams.render(name)}'
                    f'<figcaption>Figure {n[0]}. {html.escape(cap)}</figcaption></figure>')
        return m.group(0)
    text = re.sub(r"\{\{(diagram:[\w]+)\}\}", repl, text)
    heads = [h for h in re.findall(r'<h1 id="(c\d+)">(.*?)</h1>', text) if h[0] != "c0"]   # not the contents itself
    items = "".join(f'<li><a href="#{i}">{t}</a><span class="pg">{(pages or {}).get(i, "")}</span></li>' for i, t in heads)
    text = text.replace("{{toc}}", f'<ol class="toc">{items}</ol>')
    css = open(os.path.join(HERE, "style.css")).read()
    return (f'<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Initiative 2 interview guide</title>'
            f'<style>{css}</style></head><body>{text}</body></html>'), heads


def chrome_pdf(html_path, pdf_path, profile):
    subprocess.run([CHROME, "--headless=new", "--disable-gpu", "--no-pdf-header-footer", f"--user-data-dir={profile}",
                    f"--print-to-pdf={pdf_path}", "file://" + html_path], check=True, capture_output=True)


def main():
    a = sys.argv[1:]
    out = os.path.abspath(a[a.index("--out") + 1]) if "--out" in a else os.path.join(HERE, "..", "initiative-2-interview-guide.pdf")
    work = a[a.index("--keep") + 1] if "--keep" in a else tempfile.mkdtemp(prefix="i2-guide-")
    os.makedirs(work, exist_ok=True)
    profile = os.path.join(work, "chrome-profile")
    page, heads = assemble()
    hp = os.path.join(work, "guide.html")
    open(hp, "w").write(page)
    chrome_pdf(hp, os.path.join(work, "pass1.pdf"), profile)
    titles = [html.unescape(re.sub(r"<[^>]+>", "", t)) for _, t in heads]
    found = json.loads(subprocess.run(["swift", os.path.join(HERE, "find_pages.swift"), os.path.join(work, "pass1.pdf")]
                                      + titles, check=True, capture_output=True, text=True).stdout)
    pages = {i: found.get(html.unescape(re.sub(r"<[^>]+>", "", t)), "") for i, t in heads}
    page, _ = assemble(pages)
    open(hp, "w").write(page)
    chrome_pdf(hp, out, profile)
    print(f"wrote {out}; chapter pages {pages}")


if __name__ == "__main__":
    main()
