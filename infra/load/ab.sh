#!/usr/bin/env bash
# Phase 8: compare two builds by interleaving their runs (A B A B ...), so slow drift of the laptop (heat, battery,
# background work) lands on both arms instead of on one.
#
#   infra/load/ab.sh <name> <repetitions> <image-A> <image-B>
#
# Images are the ones run.sh builds and tags per commit (platform1/discount-service:<sha>); `docker images
# platform1/discount-service` lists them. An A/A comparison (the same image twice) measures the noise floor.
# Load parameters (RATE, DURATION, ...) are taken from the environment, as for run.sh, and are the same for both arms.
# Runs are named <name>-A-r<i> and <name>-B-r<i>; aggregate.py prints the comparison at the end.
set -euo pipefail
name=${1:?usage: ab.sh <name> <repetitions> <image-A> <image-B>}
reps=${2:?repetitions}
image_a=${3:?image A}
image_b=${4:?image B}
here="$(cd "$(dirname "$0")" && pwd)"
for ((i = 1; i <= reps; i++)); do
  for arm in A B; do
    image=$image_a
    [[ $arm == A ]] || image=$image_b
    echo "=== $name-$arm-r$i ($image)"
    BUILD=0 APP_IMAGE="$image" "$here/run.sh" "$name-$arm-r$i" || echo "=== $name-$arm-r$i exit=$? (kept; aggregate.py counts only VALID runs)"
  done
done
python3 "$here/aggregate.py" "$here/../k6/results" "$name-A-r" "$name-B-r"
