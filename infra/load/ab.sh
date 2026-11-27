#!/usr/bin/env bash
# Phase 8: compare builds by interleaving their runs (A B C A B C ...), so slow drift of the laptop (heat, which host
# cores macOS gives the Docker VM, background work) lands on every arm instead of on one.
#
#   infra/load/ab.sh <name> <repetitions> <image-A> <image-B> [<image-C> ...]
#
# Images are the ones run.sh builds and tags per commit (platform1/discount-service:<sha>); `docker images
# platform1/discount-service` lists them. An A/A comparison (the same image twice) measures the noise floor.
# Load parameters (RATE, DURATION, ...) come from the environment, as for run.sh, and are the same for every arm.
# OPTS_A, OPTS_B, ... give one arm its own APP_JAVA_OPTS (e.g. OPTS_B=-Dserver.tomcat.threads.max=32), so the same
# image can be compared under two settings; an arm without one uses APP_JAVA_OPTS. Each result records the JVM flags.
# Runs are named <name>-<arm>-r<i>; aggregate.py prints each consecutive pair (A vs B, B vs C, ...) at the end.
set -euo pipefail
name=${1:?usage: ab.sh <name> <repetitions> <image-A> <image-B> [<image-C> ...]}
reps=${2:?repetitions}
shift 2
(( $# >= 2 )) || { echo "ab.sh: need at least two images" >&2; exit 2; }
images=("$@")
arms=(A B C D E F)
(( ${#images[@]} <= ${#arms[@]} )) || { echo "ab.sh: at most ${#arms[@]} images" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"
for ((i = 1; i <= reps; i++)); do
  for ((a = 0; a < ${#images[@]}; a++)); do
    run="$name-${arms[$a]}-r$i"
    opts_var="OPTS_${arms[$a]}"
    opts="${!opts_var:-${APP_JAVA_OPTS:-}}"
    echo "=== $run (${images[$a]}${opts:+ with $opts})"
    BUILD=0 APP_IMAGE="${images[$a]}" APP_JAVA_OPTS="$opts" "$here/run.sh" "$run" \
      || echo "=== $run exit=$? (kept; aggregate.py counts only VALID runs, except in its all-runs table)"
  done
done
for ((a = 1; a < ${#images[@]}; a++)); do
  echo
  echo "=== ${arms[$((a - 1))]} (${images[$((a - 1))]}) vs ${arms[$a]} (${images[$a]})"
  python3 "$here/aggregate.py" "$here/../k6/results" "$name-${arms[$((a - 1))]}-r" "$name-${arms[$a]}-r"
done
