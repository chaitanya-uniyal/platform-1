#!/usr/bin/env bash
# Phase 8 diagnostic: StallProbe on the given cores, one container per core, so runs can be lined up against the
# moments the CPU itself was missing (infra/load/stall_timeline.py).
#
#   infra/load/probe.sh start <seconds> <core> [<core> ...]
#   infra/load/probe.sh collect          writes infra/k6/results/probe-<core>-<start epoch s>.txt, removes the containers
#
# Each collected file starts with `SPAN <start ms> <end ms>` (when the probe ran), so stall_timeline.py can tell "the
# probe saw no gap" from "no probe ran then". Files are never overwritten: the first version used one probe-<core>.txt,
# and a later session silently replaced the data behind earlier conclusions (found in the Phase 8 review).
#
# The probe containers are not part of the stack, so a run.sh started meanwhile needs ALLOW_FOREIGN=1. The probe on the
# app's core takes a little of its CPU (a wake-up every millisecond); a run with it is a diagnostic, and an A/B with it
# must run it for every arm.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
results="$here/../k6/results"
case "${1:-}" in
  start)
    secs=${2:?usage: probe.sh start <seconds> <core> [<core> ...]}
    shift 2
    (( $# >= 1 )) || { echo "probe.sh: name at least one core" >&2; exit 2; }
    build="$results/probe-classes"
    mkdir -p "$build"
    "$(/usr/libexec/java_home -v 21)/bin/javac" --release 21 -d "$build" "$here/StallProbe.java"
    for core in "$@"; do
      if docker inspect "stall-probe-$core" > /dev/null 2>&1; then
        echo "probe.sh: stall-probe-$core exists; run 'probe.sh collect' first" >&2
        exit 2
      fi
      docker run -d --name "stall-probe-$core" --label platform1.probe=1 --cpuset-cpus "$core" -v "$build:/probe:ro" \
        eclipse-temurin:21.0.8_9-jre-noble java -XX:+UseSerialGC -Xmx32m -cp /probe StallProbe 20 "$secs" > /dev/null
    done
    echo "probes on cores $* for ${secs}s; collect with: infra/load/probe.sh collect"
    ;;
  collect)
    for id in $(docker ps -aq --filter label=platform1.probe=1); do
      name=$(docker inspect -f '{{.Name}}' "$id")
      core=${name#/stall-probe-}
      started=$(docker inspect -f '{{.State.StartedAt}}' "$id")
      running=$(docker inspect -f '{{.State.Running}}' "$id")
      finished=$(docker inspect -f '{{.State.FinishedAt}}' "$id")
      span=$(python3 - "$started" "$running" "$finished" <<'EOF'
import calendar, sys, time
def ms(iso):   # Docker: RFC 3339 in UTC, fraction of up to 9 digits with trailing zeros trimmed (or none), then Z
    whole, _, frac = iso.rstrip("Z").partition(".")
    secs = calendar.timegm(time.strptime(whole, "%Y-%m-%dT%H:%M:%S"))
    return secs * 1000 + int((frac + "000")[:3])
start = ms(sys.argv[1])
end = int(time.time() * 1000) if sys.argv[2] == "true" else ms(sys.argv[3])
print(start // 1000, start, end)
EOF
)
      read -r start_s start_ms end_ms <<< "$span"
      out="$results/probe-$core-$start_s.txt"
      { echo "SPAN $start_ms $end_ms"; docker logs "$id" 2>&1; } > "$out"
      docker rm -f "$id" > /dev/null
      echo "$(basename "$out"): $(grep -c '^GAP ' "$out" || true) gaps over 20 ms"
    done
    ;;
  *) echo "usage: probe.sh start <seconds> <core> [<core> ...] | probe.sh collect" >&2; exit 2 ;;
esac
