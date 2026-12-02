#!/usr/bin/env bash
# Drill 1 (Initiative 2, Phase 8). Plan: "kill the new store partway through the backfill and confirm the checkpoint
# resumes correctly". Also closes the I2 Phase 3 open issue "the rate limit was shown only against an idle source".
#   eval "$(infra/drills/build.sh <dir>)"; infra/drills/backfill_store_kill.sh <run>
#
#   A. The live source under load. k6 at K6_RATE (1,000/s) against the app under OLD_ONLY (every cache miss reads
#      PostgreSQL), three windows of WINDOW_S (40 s: the unlimited backfill must last the whole window): no backfill,
#      backfill at the default 20,000 rows/s, backfill unlimited.
#      Per window: the app's evaluate p50/p99/p99.9 (server side), k6's view, PostgreSQL CPU. Redis is flushed before
#      each window, so each starts from the same cold cache; a 60 s unmeasured load warms the JVM first.
#   B. A stall: ScyllaDB is frozen (docker pause) for PAUSE_S seconds while the backfill runs: the page retries must
#      carry the job through without a restart.
#   C. A crash: ScyllaDB is SIGKILLed KILL_AT seconds into the same run. Expected: the job stops with an error (it must
#      not skip the page). After ScyllaDB restarts: the checkpoint versus the rows ScyllaDB actually kept, then the job
#      resumes from its checkpoint to the end, and a full parity-scan (both directions) must PASS.
#
# EMPTIES discount.entitlements in ScyllaDB first: the drill rebuilds it from PostgreSQL, the source of truth.
# Needs: postgres, redis, kafka, scylla, prometheus running; the baseline switches (OLD_ONLY, reads 0%, REDIS_ONLY).
# Output: infra/drills/results/backfill/<run>/ (git-ignored).
set -euo pipefail
K6_RATE="${K6_RATE:-1000}"
. "$(dirname "$0")/lib.sh"
RUN="${1:?usage: backfill_store_kill.sh <run>}"
WINDOW_S="${WINDOW_S:-40}"; PAUSE_S="${PAUSE_S:-5}"; PAUSE_AT="${PAUSE_AT:-20}"
KILL_AT="${KILL_AT:-60}"; RESUME_RATE="${RESUME_RATE:-50000}"
JOB="drill8-$RUN"
drill_init backfill "$RUN"
require_baseline
checkpoint() { cql "SELECT last_key, rows_copied, pages, status FROM discount.backfill_checkpoint WHERE job_id = '$1';" | sed -n 4p | tr -s ' '; }
scylla_rows() { cql_value "SELECT count(*) FROM discount.entitlements USING TIMEOUT 300s;"; }
empty_target() {
  cql "TRUNCATE discount.entitlements;"
  for j in "$JOB" "$JOB-limited" "$JOB-unlimited"; do   # one at a time: a conditional (LWT) delete allows no IN
    cql "DELETE FROM discount.backfill_checkpoint WHERE job_id = '$j' IF EXISTS;" > /dev/null
  done
}

toolkit migrate scylla-migrate > /dev/null
empty_target
SOURCE_ROWS=$(psql 'SELECT count(*) FROM entitlements')
say "source rows: $SOURCE_ROWS; ScyllaDB emptied"
app_up
load a-warm 60s 10s   # not measured: a fresh JVM (JIT, pools) made the first window's p99 430 ms in dev-1
say "A: JVM warmed (60 s at ${K6_RATE}/s, not measured)"

# A. ---------------------------------------------------------------------------------------------------------------
for mode in none limited unlimited; do
  docker exec infra-redis-1 redis-cli FLUSHALL > /dev/null
  if [[ $mode != none ]]; then
    rate=$([[ $mode == unlimited ]] && echo 1000000000 || echo 20000)
    toolkit_start "bf-$mode" backfill --backfill.job-id="$JOB-$mode" --backfill.rows-per-second="$rate"
    sleep 3   # the job is copying before the window starts (unlimited, it copies everything in about 60 s: dev-2)
  fi
  snap "a-$mode-before"
  ( sleep $(( WINDOW_S / 2 + 5 )); echo "$(pg_cpu)" > "$OUT/pgcpu-$mode.txt" ) &
  load "a-$mode" "${WINDOW_S}s" 5s
  snap "a-$mode-after"
  wait
  say "A $mode: postgres CPU mid-window $(cat "$OUT/pgcpu-$mode.txt") (200% = both cores)"
  say "A $mode: $(python3 "$REPO/infra/cutover/metrics.py" window "$OUT/m-a-$mode-before.txt" "$OUT/m-a-$mode-after.txt" | grep -Eo 'cache_hit=[0-9]+|cache_miss=[0-9]+|http_5xx=[0-9]+|evaluate[^ ]*' | paste -sd' ' -)"
  say "A $mode: k6 $(k6_result "a-$mode")"
  if [[ $mode != none ]]; then
    docker stop -t 30 "bf-$mode" > /dev/null
    toolkit_finish "bf-$mode" || true
  fi
done
app_down
empty_target
say "A done; ScyllaDB emptied again"

# B + C. -----------------------------------------------------------------------------------------------------------
T0=$(now)
toolkit_start bf-crash backfill --backfill.job-id="$JOB"
sleep "$PAUSE_AT"
docker pause infra-scylla-1 > /dev/null; say "B: ScyllaDB PAUSED (frozen) at $(since "$T0") s"
sleep "$PAUSE_S"
docker unpause infra-scylla-1 > /dev/null; say "B: ScyllaDB unpaused after ${PAUSE_S} s"
sleep $(( KILL_AT - PAUSE_AT - PAUSE_S ))
say "C: checkpoint just before the kill: $(checkpoint "$JOB")"
docker kill -s KILL infra-scylla-1 > /dev/null; KILLED=$(now); say "C: ScyllaDB SIGKILLed at $(since "$T0") s"
rc=0; toolkit_finish bf-crash || rc=$?
say "C: the backfill exited $(since "$KILLED") s after the kill, exit code $rc"
grep -E "page write failed|failed [0-9]+ times|ERROR|Exception:" "$OUT/bf-crash.log" | sed -E 's/^.*(WARN|ERROR) [0-9]+ --- \[[^]]*\] \[[^]]*\] \[[^]]*\] //' \
  | cut -c1-240 | head -12 | tee -a "$OUT/drill.txt"

docker start infra-scylla-1 > /dev/null; STARTED=$(now)
until [[ "$(docker inspect -f '{{.State.Health.Status}}' infra-scylla-1)" == healthy ]]; do
  sleep 2; python3 -c "import sys; sys.exit(0 if $(now) - $STARTED < 300 else 1)" || fail "ScyllaDB not healthy after 300 s"
done
say "C: ScyllaDB healthy again $(since "$STARTED") s after the start"
docker logs --since "$(python3 -c "import datetime; print(datetime.datetime.fromtimestamp($STARTED, datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ'))")" infra-scylla-1 2>&1 \
  | grep -iE "commitlog|replay" | head -8 > "$OUT/scylla-restart.txt" || true
CP=$(checkpoint "$JOB"); say "C: checkpoint after the restart: $CP"
LAST=$(echo "$CP" | awk -F'|' '{gsub(/ /, "", $1); print $1}')
COPIED=$(echo "$CP" | awk -F'|' '{gsub(/ /, "", $2); print $2}')
KEPT=$(scylla_rows)
BEHIND=$(psql "SELECT count(*) FROM entitlements WHERE user_id <= '$LAST'")
say "C: rows the checkpoint says are copied: $COPIED (PostgreSQL rows up to its last key: $BEHIND); rows ScyllaDB kept: $KEPT; difference $(( KEPT - COPIED )) (negative = acknowledged writes behind the checkpoint were lost)"

toolkit bf-resume backfill --backfill.job-id="$JOB" --backfill.rows-per-second="$RESUME_RATE" || fail "the resumed backfill failed"
grep -o "starting after key.*" "$OUT/bf-resume.log" | head -1 | sed 's/^/C: resume: /' | tee -a "$OUT/drill.txt"
say "C: checkpoint at the end: $(checkpoint "$JOB")"
say "C: rows in ScyllaDB at the end: $(scylla_rows) (source $SOURCE_ROWS)"
rc=0; scan scan-final || rc=$?
say "C: full parity-scan exit $rc (0 = PASS); reported users (at most 10 per class): $(wc -l < "$OUT/scan-final-found.txt" | tr -d ' ')"
head -20 "$OUT/scan-final-found.txt" | sed 's/^/  /' | tee -a "$OUT/drill.txt"
say "done: $(switches)"
