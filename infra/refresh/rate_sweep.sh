#!/bin/bash
# Initiative 3a, Phase 6. rate_sweep.sh <percent> <workers> <name> <rate>... : for each fixed write rate (rows/s per
# process, adaptive off), a fresh SYNTHETIC rule change on <percent>% of the usr- users (rule_change.sql), a VACUUM
# (no parallel workers: the container's /dev/shm is 64 MB), then throttle_run.sh with the read probe. What each rate
# costs the store's readers and what it costs in cycle time. Extra work args: WORK_ARGS="--throttle.x=y ...".
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
C=infra-postgres-1
percent=$1; workers=$2; name=$3; shift 3
for rate in "$@"; do
  echo "== rate $rate rows/s, $percent% rule change, $workers workers ($(date '+%H:%M:%S'))"
  docker exec -i $C psql -U discount -d discount -v action=change -v percent="$percent" -f - < "$here/rule_change.sql" \
    | grep -E 'UPDATE|Time|^ *[0-9]' | tr '\n' ' '; echo
  docker exec -i $C psql -U discount -d discount -q -c "SET max_parallel_maintenance_workers = 0" -c "VACUUM (ANALYZE) entitlements"
  # probe: 20 s idle + the cycle (at least rows / rate) + 30 s
  secs=$(( 20 + percent * 50000 / rate + 60 ))
  # shellcheck disable=SC2086
  "$here/throttle_run.sh" "$workers" "${name}-${rate}" "$secs" --throttle.adaptive=false \
    --throttle.max-rows-per-second="$rate" --throttle.min-rows-per-second=1 ${WORK_ARGS:-}
done
