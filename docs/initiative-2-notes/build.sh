#!/usr/bin/env bash
# Rebuilds initiative-2-study-notes.pdf from source/ with one command, then checks every cited code identifier
# against the repository. Needs only python3, Google Chrome and swift (the Initiative 1 notes' toolchain; no installs).
#   docs/initiative-2-notes/build.sh
# Inputs it reads (refresh them only on purpose, each script says how):
#   source/samples/*.txt and source/data/schema-*.tsv   <- source/capture_samples.sh <app-image> <toolkit-jar> (Docker)
#   source/data/testcases|verify*-<date>.*              <- source/collect_test_results.py after a `mvn -B clean verify`
#   docs/data/i2-*, docs/HANDBOOK.md and git history BASE..END (set in source/build.py)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d -t i2-book)"
python3 "$here/source/build.py" --out "$here/initiative-2-study-notes.pdf" --keep "$work"
python3 "$here/source/check_identifiers.py" "$work/book.html"
echo "intermediate files (book.html, pass1.pdf) in $work"
