#!/usr/bin/env bash
# Drill 2 (Initiative 2, Phase 8). Plan: "inject write failures into the dual-write path and confirm the parity
# dashboard shows them". Also: what happens when a dual write half-succeeds, and how it is repaired.
#   eval "$(infra/drills/build.sh <dir>)"; infra/drills/dualwrite_faults.sh <run>
#
#   0. The stores are equal (parity-scan PASS). The app runs in its container, connected to ScyllaDB THROUGH the fault
#      proxy (toxiproxy:9142); parity-sample and parity-scan connect directly.
#   1. DUAL_OLD_PRIMARY, the app's link to ScyllaDB cut for OUTAGE_S while N order events flow (users
#      usr-<FIRST>.., versions VBASE+i). Expected: every event still applied (PostgreSQL + outbox); the ScyllaDB writes
#      fail and are owed; the parity dashboard shows the divergence (confirmed STALE_IN_NEW, outbox backlog, failed
#      dual writes); after the link returns the relay drains the outbox and the mismatch rate goes back to 0. Every
#      10 s, the dashboard's own queries are read from Prometheus into timeline.txt.
#   2. DUAL_NEW_PRIMARY, a half-succeeded dual write: rows of K users are locked in PostgreSQL by the drill; their
#      events write ScyllaDB (the primary) and then block on the lock; the drill terminates each blocked PostgreSQL
#      session (the PostgreSQL write fails after the ScyllaDB write succeeded), then releases the locks. The events are
#      retried through Kafka. Then: what does each store hold for those users, and what does parity-scan report?
#   3. reconcile (still under DUAL_NEW_PRIMARY: the rollback runbook), back to the baseline; parity-scan must PASS.
# Needs: postgres, redis, kafka, scylla, prometheus running; the baseline switches; nothing on 9464.
# Output: infra/drills/results/dualwrite/<run>/ (git-ignored).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
RUN="${1:?usage: dualwrite_faults.sh <run>}"
N="${N:-30000}"; FIRST="${FIRST:-100001}"; K="${K:-5}"; KFIRST="${KFIRST:-200001}"
BASE_S="${BASE_S:-120}"; OUTAGE_S="${OUTAGE_S:-180}"; AFTER_S="${AFTER_S:-180}"
drill_init dualwrite "$RUN"
require_baseline
VBASE="${VBASE:-$(next_version)}"
say "event versions from $VBASE (above every stored version)"
cleanup() {
  local rc=$?
  sampler_stop || true; [[ -n "${POLLER:-}" ]] && kill "$POLLER" 2>/dev/null || true
  [[ $rc == 0 ]] || restore_baseline
}
trap cleanup EXIT

timeline() {   # every 10 s: the parity dashboard's queries (with [1m] for $__rate_interval)
  while :; do
    printf '%s ratio5m[%s] confirmed1m[%s] dualwrite_not_ok1m[%s] outbox[%s] oldest_s[%s] connected[%s] firing[%s]\n' \
      "$(date '+%H:%M:%S')" "$(promq 'parity:sample_mismatch_ratio:rate5m')" \
      "$(promq 'sum by (class) (rate(parity_sample_mismatches_total[1m])) > 0')" \
      "$(promq 'sum by (path, result) (rate(entitlement_dualwrite_new_total{result!="ok"}[1m])) > 0')" \
      "$(promq 'sum(entitlement_outbox_pending)')" "$(promq 'max(entitlement_outbox_oldest_age_seconds)')" \
      "$(promq 'min(entitlement_store_new_connected)')" \
      "$(curl -s 127.0.0.1:9090/api/v1/alerts | python3 -c 'import json,sys; print(",".join(sorted(a["labels"]["alertname"] for a in json.load(sys.stdin)["data"]["alerts"] if a["state"]=="firing")))')" \
      >> "$OUT/timeline.txt"
    sleep 10
  done
}
mark() { echo "---- $(date '+%H:%M:%S') $*" >> "$OUT/timeline.txt"; say "$*"; }

# 0. ---------------------------------------------------------------------------------------------------------------
scan scan-0-gate || fail "the stores are not equal before the drill (see $OUT/scan-0-gate.log)"
faults_up
app_up toxiproxy:9142
strategy DUAL_OLD_PRIMARY; sleep 7
produce warm "$FIRST" 100 "$VBASE"
say "warm-up: 100 events processed in $(wait_processed warm 100) s; outbox $(outbox); ScyllaDB session $(metric entitlement_store_new_connected)"
[[ "$(metric entitlement_store_new_connected)" == 1 ]] || fail "the app has no ScyllaDB session through the proxy"

# 1. ---------------------------------------------------------------------------------------------------------------
sampler_start $(( BASE_S + OUTAGE_S + AFTER_S + 600 ))
timeline & POLLER=$!
mark "1. baseline for ${BASE_S}s (DUAL_OLD_PRIMARY, link up)"
sleep "$BASE_S"
snap 1-before
link down; CUT=$(now); mark "1. LINK DOWN: the app cannot reach ScyllaDB"
produce outage $(( FIRST + 100 )) "$N" $(( VBASE + 100 ))
say "1. $N events produced; all processed after $(wait_processed outage "$N" 600) s from the end of production; outbox $(outbox)"
sleep $(python3 -c "print(max(0, int($OUTAGE_S - ($(now) - $CUT))))")
snap 1-outage
say "1. end of outage ($(since "$CUT") s): app $(python3 "$REPO/infra/cutover/metrics.py" window "$OUT/m-1-before.txt" "$OUT/m-1-outage.txt" | grep -Eo 'http_5xx=[0-9]+')," \
    "dual writes: $(grep -E '^entitlement_dualwrite_new_total' "$OUT/m-1-outage.txt" | sed -E 's/entitlement_dualwrite_new_total\{path="([^"]+)",result="([^"]+)"\} /\1\/\2=/' | paste -sd' ' -)," \
    "outbox failed $(grep -E '^entitlement_outbox_failed_total' "$OUT/m-1-outage.txt" | awk '{print $2}'), events $(grep -E '^entitlement_events_total' "$OUT/m-1-outage.txt" | sed -E 's/entitlement_events_total\{result="([^"]+)"\} /\1=/' | paste -sd' ' -)"
say "1. dashboard at the end of the outage: ratio5m $(promq 'parity:sample_mismatch_ratio:rate5m'); by class $(promq 'parity:sample_mismatch_ratio_by_class:rate5m > 0'); outbox $(promq 'sum(entitlement_outbox_pending)'), oldest $(promq 'max(entitlement_outbox_oldest_age_seconds)') s; sampler totals: keys $(sampler_metric parity_sample_keys_total) mismatches $(sampler_metric parity_sample_mismatches_total)"
say "1. expected sampled ratio while all $N rows are owed: $(python3 -c "print(f'{$N / $(psql 'SELECT count(*) FROM entitlements'):.6f}')") (share of rows changed)"
link up; RESTORED=$(now); mark "1. LINK UP"
until [[ "$(outbox)" == 0 ]]; do
  sleep 1; python3 -c "import sys; sys.exit(0 if $(now) - $RESTORED < 600 else 1)" || fail "the outbox did not drain in 600 s"
done
mark "1. outbox drained $(since "$RESTORED") s after the link came back"
M0=$(sampler_metric parity_sample_mismatches_total)
sleep "$AFTER_S"
snap 1-after
say "1. after ${AFTER_S}s more: mismatches confirmed since the drain $(( $(sampler_metric parity_sample_mismatches_total) - M0 )) (suspects found before the drain may still confirm in the first ~10 s); clean_seconds $(sampler_metric parity_sample_clean_seconds); ratio5m $(promq 'parity:sample_mismatch_ratio:rate5m')"
docker logs infra-app-1 2>&1 | grep -E "outbox relay delivered|ScyllaDB connected again|cannot connect" | head -3 | cut -c1-300 | tee -a "$OUT/drill.txt" || true
kill "$POLLER" 2>/dev/null || true; POLLER=
sampler_stop

# 2. ---------------------------------------------------------------------------------------------------------------
strategy DUAL_NEW_PRIMARY; sleep 7
say "2. strategy DUAL_NEW_PRIMARY"
USERS=$(python3 -c "print(','.join(\"'usr-%07d'\" % ($KFIRST + i) for i in range($K)))")
psql "SELECT user_id, version FROM entitlements WHERE user_id IN ($USERS) ORDER BY user_id" > "$OUT/2-postgres-before.txt"
docker exec -e PGAPPNAME=drill-lock infra-postgres-1 psql -U discount -d discount -c \
  "BEGIN; SELECT count(*) FROM (SELECT 1 FROM entitlements WHERE user_id IN ($USERS) FOR UPDATE) l; SELECT pg_sleep(600); COMMIT;" \
  > "$OUT/2-lock.log" 2>&1 &
LOCKER=$!
sleep 2
say "2. $K rows locked by the drill (session drill-lock)"
produce half "$KFIRST" "$K" $(( VBASE + 1000000 ))
killed=0; T=$(now)
while [[ $killed -lt $K ]]; do
  n=$(psql "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND application_name <> 'drill-lock' AND query ILIKE 'INSERT INTO entitlements%'")
  killed=$(( killed + n ))
  sleep 0.5
  python3 -c "import sys; sys.exit(0 if $(now) - $T < 120 else 1)" || fail "only $killed PostgreSQL writes blocked on the lock in 120 s"
done
say "2. $killed blocked PostgreSQL writes terminated (each after its ScyllaDB write)"
psql "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'drill-lock'" > /dev/null
wait "$LOCKER" 2>/dev/null || true
say "2. locks released; retries: $(wait_processed half "$K" 120) s until every event was processed"
sleep 5
say "2. after the retries: events $(metric entitlement_events_total result=applied) applied, $(metric entitlement_events_total result=stale) stale, $(metric entitlement_events_total result=dead_letter) dead-lettered (app totals)"
for i in $(seq 0 $(( K - 1 ))); do
  u=$(printf 'usr-%07d' $(( KFIRST + i )))
  say "2. $u postgres version $(psql "SELECT version FROM entitlements WHERE user_id = '$u'"), scylla version $(cql_value "SELECT version FROM discount.entitlements WHERE user_id = '$u';"), event version $(( VBASE + 1000000 + i ))"
done
rc=0; scan scan-2-half || rc=$?
say "2. parity-scan exit $rc; reported: $(paste -sd' ' "$OUT/scan-2-half-found.txt")"

# 3. ---------------------------------------------------------------------------------------------------------------
# The rollback runbook from DUAL_NEW_PRIMARY: reconcile while ScyllaDB is still the source of truth (reconcile copies
# newer ScyllaDB rows to PostgreSQL only then), and only then hand the role back to PostgreSQL.
toolkit reconcile reconcile --reconcile.repair=true --backfill.rows-per-second=1000000 || true
strategy DUAL_OLD_PRIMARY; strategy OLD_ONLY; sleep 7
rc=0; scan scan-3-final || rc=$?
say "3. final parity-scan exit $rc (0 = PASS)"
app_down
faults_down
say "done: $(switches)"
