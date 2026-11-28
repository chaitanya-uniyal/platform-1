#!/usr/bin/env bash
# Rebuilds initiative-1-study-notes.pdf from source/ with one command, then checks every cited code identifier
# against the repository. Needs only python3, Google Chrome and swift (all present on the build Mac; no installs).
#   docs/initiative-1-notes/build.sh            (source/capture_samples.sh refreshes the command outputs; needs Docker)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d -t i1-book)"
python3 "$here/source/build.py" --out "$here/initiative-1-study-notes.pdf" --keep "$work"
python3 "$here/source/check_identifiers.py" "$work/book.html"
echo "intermediate files (book.html, pass1.pdf) in $work"
