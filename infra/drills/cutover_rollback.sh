#!/usr/bin/env bash
# Drill 4 (Initiative 2, Phase 8). Plan: "practise the rollback at every cutover percentage". Also measures what a SLOW
# ScyllaDB costs the read path (I2 Phase 6 open issue: ScyllaDB reads used the write path's 1 s request timeout).
#   eval "$(infra/drills/build.sh <dir>)"; infra/drills/cutover_rollback.sh <run>
#
#   0. parity-scan PASS (the gate's evidence, valid for parity-gate-max-age = 1 hour). The app in its container, its
#      ScyllaDB link through the fault proxy. DUAL_OLD_PRIMARY, shadow reads on.
#   1. For each step 1, 10, 50, 100%: raise new-store-reads, then roll back to 0% UNDER load (k6 at K6_RATE, 40 s; the
#      UPDATE 20 s in): the time from the UPDATE to the last read ScyllaDB served (polled every 0.5 s), errors, the
#      window's server and k6 numbers.
#   2. The write strategy at 100% reads: DUAL_NEW_PRIMARY while EVENTS order events flow, then back to DUAL_OLD_PRIMARY,
#      then reads back to 0%: a rollback from "ScyllaDB is the source of truth". parity-scan must PASS afterwards.
#   3. A slow ScyllaDB at 50%: +SLOW_MS on the app's link (toxiproxy latency, both directions) during 40 s of load;
#      then the rollback to 0% while it is still slow.
#   4. Back to the baseline (toxic removed, reads 0%, shadow off, OLD_ONLY).
# Needs: postgres, redis, kafka, scylla, prometheus running; the baseline switches.
# Output: infra/drills/results/rollback/<run>/ (git-ignored).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
RUN="${1:?usage: cutover_rollback.sh <run>}"
EVENTS="${EVENTS:-5000}"; EFIRST="${EFIRST:-300001}"; SLOW_MS="${SLOW_MS:-500}"
drill_init rollback "$RUN"
require_baseline
VBASE="${VBASE:-$(next_version)}"
cleanup() {
  local rc=$?
  curl -s -X DELETE "$TOXI/proxies/scylla/toxics/slow" > /dev/null 2>&1 || true
  [[ $rc == 0 ]] || restore_baseline
}
trap cleanup EXIT

window_line() { python3 "$REPO/infra/cutover/metrics.py" window "$OUT/m-$1-before.txt" "$OUT/m-$1-after.txt" \
  | grep -Eo '(reads_[a-z]+|scylla_share|fallback_[a-z_]+|shadow_[a-z_]+|http_5xx|evaluate[a-z0-9_]*)=[^ ]+' | paste -sd' ' -; }
rollback_under_load() {   # rollback_under_load <name>: load; 20 s in, reads -> 0%; time to the last ScyllaDB-served read
  snap "$1-before"
  load "$1" 40s 5s &
  local loader=$! start last prev cur
  sleep 25
  prev=$(metric entitlement_store_read_seconds_count store=scylla)
  start=$(now); last=$start
  reads 0 true
  while :; do
    sleep 0.5
    cur=$(metric entitlement_store_read_seconds_count store=scylla)
    if [[ "$cur" != "$prev" ]]; then last=$(now); prev=$cur; fi
    python3 -c "import sys, time; t = time.time(); sys.exit(0 if t - $last >= 10 or t - $start >= 60 else 1)" && break
  done
  wait "$loader"
  snap "$1-after"
  say "$1: last ScyllaDB-served read $(python3 -c "print(f'{$last - $start:.1f}')") s after the rollback UPDATE (polled every 0.5 s)"
  say "$1: $(window_line "$1")"
  say "$1: k6 $(k6_result "$1")"
}

# 0. ---------------------------------------------------------------------------------------------------------------
faults_up
app_up toxiproxy:9142
strategy DUAL_OLD_PRIMARY; sleep 7
scan scan-0-gate || fail "the stores are not equal (see $OUT/scan-0-gate.log)"
say "0. gate PASS recorded; DUAL_OLD_PRIMARY"
load warm 30s 5s   # not measured: a fresh JVM made the first window's server p99 1,215 ms in before-1
say "0. JVM warmed (30 s at ${K6_RATE:-500}/s, reads 0%, not measured)"

# 1. ---------------------------------------------------------------------------------------------------------------
for pct in 1 10 50 100; do
  reads "$pct" true; sleep 7
  say "1. new-store-reads $pct% (shadow on)"
  rollback_under_load "rb-$pct"
done

# 2. ---------------------------------------------------------------------------------------------------------------
reads 100 true; sleep 7
strategy DUAL_NEW_PRIMARY; sleep 7
say "2. reads 100%, strategy DUAL_NEW_PRIMARY (ScyllaDB is the source of truth)"
snap 2-before
produce primary "$EFIRST" "$EVENTS" "$VBASE" &
load 2-new-primary 40s 5s
wait
say "2. $EVENTS events processed in $(wait_processed primary "$EVENTS" 300) s after the load window"
snap 2-after
say "2. under DUAL_NEW_PRIMARY: $(window_line 2) | k6 $(k6_result 2-new-primary)"
strategy DUAL_OLD_PRIMARY; sleep 7
say "2. strategy back to DUAL_OLD_PRIMARY (PostgreSQL is the source of truth again)"
rollback_under_load rb-strategy
rc=0; scan scan-2-after-new-primary || rc=$?
say "2. parity-scan after the write-strategy rollback: exit $rc (0 = PASS); reported: $(paste -sd' ' "$OUT/scan-2-after-new-primary-found.txt")"

# 3. ---------------------------------------------------------------------------------------------------------------
[[ $rc == 0 ]] || scan scan-3-gate || fail "no recent parity-scan PASS: cannot raise reads for step 3"
reads 50 true; sleep 7
snap 3-fast-before; load 3-fast 30s 5s; snap 3-fast-after
say "3. 50%, ScyllaDB at normal speed: $(window_line 3-fast) | k6 $(k6_result 3-fast)"
toxic_add slow latency downstream "{\"latency\":$SLOW_MS,\"jitter\":0}"
say "3. ScyllaDB SLOW: +${SLOW_MS} ms on every response to the app (toxiproxy)"
snap 3-slow-before; load 3-slow 30s 5s; snap 3-slow-after
say "3. 50%, ScyllaDB slow: $(window_line 3-slow) | k6 $(k6_result 3-slow)"
rollback_under_load rb-slow
toxic_rm slow
say "3. ScyllaDB back to normal speed"

# 4. ---------------------------------------------------------------------------------------------------------------
reads 0 false; strategy OLD_ONLY; sleep 7
app_down
faults_down
say "done: $(switches)"
