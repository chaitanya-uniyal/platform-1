#!/usr/bin/env bash
# Rebuilds initiative-1-interview-guide.pdf with one command, then runs the content checks (no code names in the text;
# every number traceable to the study book, the HANDBOOK or docs/data). Needs python3, Google Chrome and swift.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d -t i1-guide)"
python3 "$here/source/build.py" --out "$here/initiative-1-interview-guide.pdf" --keep "$work"
python3 "$here/source/check.py" "$here/initiative-1-interview-guide.pdf"
