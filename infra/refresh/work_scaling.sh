#!/bin/bash
# Initiative 3a, Phase 3. work_scaling.sh <shards> <workers...>: for each worker count, plan a fresh COST cycle of
# <shards> shards (latest cost model), then run `work` with that many workers in one process; prints the RESULT lines.
# Needs a cost model (calibrate). Every run rewrites every user's entitlement (updated_at only; OLD_ONLY only).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
shards=$1; shift
run() { "$JAVA_HOME/bin/java" -jar "$JAR" "$@" --spring.profiles.active=local; }
for w in "$@"; do
  run plan --plan.shards="$shards" > "$out/plan_${shards}_w$w.log" 2>&1 || { echo "plan failed"; exit 1; }
  cycle=$(grep -o 'RESULT plan cycle_id=[0-9]*' "$out/plan_${shards}_w$w.log" | grep -o '[0-9]*$')
  echo "== shards=$shards workers=$w cycle=$cycle $(date '+%H:%M:%S') $(pmset -g batt | grep -o '[0-9]*%; [a-z]*')"
  pool=$(( 3 * w > 24 ? 3 * w : 24 ))
  run work --work.cycle-id="$cycle" --work.workers="$w" --spring.datasource.hikari.maximum-pool-size=$pool \
    > "$out/work_${shards}_w$w.log" 2>&1
  echo "exit=$?"; grep -h 'RESULT' "$out/work_${shards}_w$w.log" | sed -E 's/^.*RESULT/RESULT/'
done
