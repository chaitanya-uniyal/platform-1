#!/usr/bin/env bash
# Drill 5 (Initiative 2 completion audit). The plan's last two steps, never run before, on the local stack and back:
#   step 7 "Flip the source of truth. Writes now go to the new store first. Reverse dual-writing continues for a
#          safety window."  step 8 "Decommission. Stop writes to the old store, keep a snapshot for a defined
#          period, then delete."
#   eval "$(infra/drills/build.sh <dir>)"; infra/drills/flip_decommission.sh <run>
#
#   0. A safety copy (pg_dump of entitlements, independent of the code under test). The app (its Flyway applies V14).
#      DUAL_OLD_PRIMARY, parity-scan PASS, reads 1 -> 10 -> 50 -> 100%.
#   1. The flip: DUAL_NEW_PRIMARY. NEW_ONLY at once must be refused (shipped window 24 hours); the window is set to
#      WINDOW (audited, with the reason). Under load and EVENTS order events: a scan, NEW_ONLY inside the window refused,
#      NEW_ONLY once it has passed.
#   2. Under NEW_ONLY, EVENTS more events: ScyllaDB gets them, PostgreSQL does not. The rollback rehearsal: back to
#      DUAL_NEW_PRIMARY; reads to 0% must be refused (the defect fixed by V14); reconcile copies what PostgreSQL missed;
#      a PASS; now the rollback is accepted (shown in a rolled-back transaction).
#   3. NEW_ONLY again (window again; scan-2 is the PASS), EVENTS more events. TRUNCATE without a snapshot refused;
#      decommission-snapshot; decommission-delete under load; DUAL_NEW_PRIMARY refused while deleted; purge refused
#      (30-day retention).
#   4. The way back: decommission-restore; reads to 0% refused until reconcile + PASS; then reads 0%, OLD_ONLY,
#      window back to 24 hours: the baseline. A final parity-scan.
# Needs: postgres, redis, kafka, scylla, prometheus running; the baseline switches. About 30 minutes (5 full scans).
# Output: infra/drills/results/decommission/<run>/ (git-ignored), snapshots in its snapshots/ directory.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
RUN="${1:?usage: flip_decommission.sh <run>}"
WINDOW="${WINDOW:-2 minutes}"; WINDOW_S="${WINDOW_S:-120}"
EVENTS="${EVENTS:-2000}"; EFIRST="${EFIRST:-400001}"
drill_init decommission "$RUN"
require_baseline
SNAPDIR="$OUT/snapshots"; mkdir -p "$SNAPDIR"
export TOOLKIT_MOUNT="$SNAPDIR:/snapshots"
DEC=(--decommission.snapshot-dir=/snapshots)
FAST=(--backfill.rows-per-second=1000000)   # reconcile pages with the backfill's settings
VBASE="${VBASE:-$(next_version)}"

pg() { docker exec infra-postgres-1 psql -U discount -d discount -v ON_ERROR_STOP=1 -tAc "$1" 2>&1; }
refused() {   # refused <label> <sql>: the database must refuse it; logs the guard's words
  local msg
  if msg=$(pg "$2"); then fail "$1 was ACCEPTED"; fi
  say "   refused as expected ($1): $(echo "$msg" | grep -o 'ERROR: .*' | head -1)"
}
state() { psql "SELECT 'behind_since=' || coalesce(behind_since::text, '-') || ' written_again_at=' || coalesce(written_again_at::text, '-')
                || ' deleted_at=' || coalesce(deleted_at::text, '-') || ' deleted_snapshot=' || coalesce(deleted_snapshot::text, '-')
                FROM old_store_state"; }
window() { psql "SET LOCAL audit.reason = '$2'; UPDATE migration_settings SET setting_value = '$1' WHERE setting_key = 'flip-safety-window'" > /dev/null; }
pg_version() { psql "SELECT coalesce(max(version), -1) FROM entitlements WHERE user_id = '$1'"; }
scylla_version() { cql_value "SELECT version FROM discount.entitlements WHERE user_id = '$1'"; }
user() { printf 'usr-%07d' "$1"; }
batch_check() {   # batch_check <label> <first-user-number> <version-base>: the batch's first and last user in both stores
  local f l; f=$(user "$2"); l=$(user $(( $2 + EVENTS - 1 )))
  say "   $1: $f postgres=$(pg_version "$f") scylla=$(scylla_version "$f"); $l postgres=$(pg_version "$l") scylla=$(scylla_version "$l") (event versions $3..$(( $3 + EVENTS - 1 )))"
}
pg_has_batch() {   # pg_has_batch <first-user-number> <version-base>: rows of the batch at the event's version in PostgreSQL
  psql "SELECT count(*) FROM entitlements WHERE user_id BETWEEN '$(user "$1")' AND '$(user $(( $1 + EVENTS - 1 )))' AND version >= $2"
}
events() {   # events <batch> <first-user-number> <version-base>
  produce "$1" "$2" "$EVENTS" "$3"
  say "   batch $1: $EVENTS events, all processed in $(wait_processed "$1" "$EVENTS") s"
}
switch_to() {   # switch_to <strategy>: the UPDATE, then wait until the app APPLIES it (its own gauge), at most 30 s.
  # A fixed sleep is not enough: the strategy is refreshed in the background, about 5 s, not a hard bound (run-1).
  strategy "$1"; SWITCHED=$(now)
  until [[ "$(metric entitlement_write_strategy strategy="$1")" == 1 ]]; do
    sleep 0.5
    python3 -c "import sys; sys.exit(0 if $(now) - $SWITCHED < 30 else 1)" || fail "the app did not apply $1 within 30 s"
  done
  say "   the app applies $1 $(since "$SWITCHED") s after the UPDATE"
}
wait_propagation() {   # V15: a snapshot waits switch-propagation after NEW_ONLY took effect
  local left; left=$(psql "SELECT greatest(0, ceil(extract(epoch FROM o.strategy_since + s.setting_value::interval - now())))::int
                           FROM old_store_state o, migration_settings s WHERE s.setting_key = 'switch-propagation'")
  [[ "$left" == 0 ]] || { say "   waiting $left s for switch-propagation"; sleep "$left"; }
}
wait_window() {   # wait_window <epoch-of-the-flip>
  local left; left=$(python3 -c "print(max(0, int($WINDOW_S - ($(now) - $1)) + 2))")
  [[ "$left" == 0 ]] || { say "   waiting $left s for the safety window to pass"; sleep "$left"; }
}

cleanup() {   # after a failure: walk back to the baseline whatever step failed (the evidence stays in the logs)
  local rc=$?
  [[ $rc == 0 ]] && return
  say "walking back after the failure: $(state)"
  if [[ "$(psql "SELECT deleted_at IS NOT NULL FROM old_store_state")" == t ]]; then
    toolkit cleanup-restore decommission-restore "${DEC[@]}" \
      || say "RESTORE FAILED: restore from the safety copy: docker exec -i infra-postgres-1 pg_restore -U discount -d discount --data-only < $OUT/entitlements-before.dump"
  fi
  [[ "$(psql "SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy'")" == NEW_ONLY ]] \
    && { strategy DUAL_NEW_PRIMARY || true; sleep 7; }
  if [[ "$(psql "SELECT behind_since IS NOT NULL FROM old_store_state")" == t ]]; then
    toolkit cleanup-reconcile reconcile --reconcile.repair=true "${FAST[@]}" || true
    scan cleanup-scan || true
  fi
  window '24 hours' 'drill 5 cleanup' || true
  restore_baseline
}
trap cleanup EXIT

# 0. ---------------------------------------------------------------------------------------------------------------
docker exec infra-postgres-1 pg_dump -U discount -d discount -Fc -t entitlements > "$OUT/entitlements-before.dump"
say "0. safety copy: pg_dump of entitlements, $(du -h "$OUT/entitlements-before.dump" | cut -f1); rows $(psql "SELECT count(*) FROM entitlements")"
app_up
say "   Flyway at V$(psql "SELECT max(version::int) FROM flyway_schema_history WHERE success"); window $(psql "SELECT setting_value FROM migration_settings WHERE setting_key = 'flip-safety-window'"), retention $(psql "SELECT setting_value FROM migration_settings WHERE setting_key = 'old-store-snapshot-retention'")"
switch_to DUAL_OLD_PRIMARY
scan scan-0-gate || fail "the stores are not equal (see $OUT/scan-0-gate.log)"
for p in 1 10 50 100; do reads "$p" false; done
sleep 7
say "   $(switches)"

# 1. ---------------------------------------------------------------------------------------------------------------
switch_to DUAL_NEW_PRIMARY; FLIP=$SWITCHED
say "1. the flip: $(switches)"
refused "NEW_ONLY at once, shipped window" "UPDATE migration_settings SET setting_value = 'NEW_ONLY' WHERE setting_key = 'entitlement-write-strategy'"
window "$WINDOW" "drill 5: the shipped 24 hours is one daily traffic cycle; this laptop drill holds $WINDOW"
load flip 60s 5s &
LOADER=$!
events a "$EFIRST" "$VBASE"
batch_check "batch a (both stores written, ScyllaDB first)" "$EFIRST" "$VBASE"
refused "NEW_ONLY inside the window" "UPDATE migration_settings SET setting_value = 'NEW_ONLY' WHERE setting_key = 'entitlement-write-strategy'"
wait "$LOADER"; say "   k6 during the window: $(k6_result flip)"
scan scan-1-window || fail "parity-scan during the window FAILED"
wait_window "$FLIP"
switch_to NEW_ONLY
say "   NEW_ONLY accepted $(python3 -c "print(int($(now) - $FLIP))") s after the flip: $(switches); $(state)"

# 2. ---------------------------------------------------------------------------------------------------------------
B=$(( EFIRST + EVENTS )); VB=$(( VBASE + EVENTS ))
events b "$B" "$VB"
batch_check "batch b under NEW_ONLY" "$B" "$VB"
[[ "$(pg_has_batch "$B" "$VB")" == 0 ]] || fail "PostgreSQL got NEW_ONLY writes"
switch_to DUAL_NEW_PRIMARY; LEFT=$SWITCHED
say "2. rollback rehearsal: $(switches); $(state)"
refused "reads to 0% right after NEW_ONLY" "UPDATE feature_flags SET rollout_pct = 0 WHERE flag_key = 'new-store-reads'"
toolkit reconcile-2 reconcile --reconcile.repair=true "${FAST[@]}" || fail "reconcile left differences"
say "   PostgreSQL rows of batch b at the event's version after reconcile: $(pg_has_batch "$B" "$VB") of $EVENTS"
scan scan-2 || fail "parity-scan after reconcile FAILED"
say "   $(state)"
pg "BEGIN; UPDATE feature_flags SET rollout_pct = 0 WHERE flag_key = 'new-store-reads'; ROLLBACK;" > /dev/null \
  || fail "the rollback was still refused after reconcile + PASS"
say "   the rollback to 0% is accepted now (run in a transaction that was rolled back)"

# 3. ---------------------------------------------------------------------------------------------------------------
wait_window "$LEFT"   # scan-2 started after this DUAL_NEW_PRIMARY: it is the gate's PASS
switch_to NEW_ONLY
C=$(( B + EVENTS )); VC=$(( VB + EVENTS ))
events c "$C" "$VC"
[[ "$(pg_has_batch "$C" "$VC")" == 0 ]] || fail "PostgreSQL got NEW_ONLY writes"
say "3. decommission: $(switches); batch c only in ScyllaDB"
refused "TRUNCATE without a snapshot" "TRUNCATE entitlements"
wait_propagation
toolkit snapshot-1 decommission-snapshot "${DEC[@]}" || fail "decommission-snapshot failed"
SID=$(psql "SELECT max(snapshot_id) FROM old_store_snapshots")
say "   snapshot $SID: $(ls -l "$SNAPDIR" | awk 'NR > 1 {print $5, $9}')"
snap delete-before
load delete 60s 5s &
LOADER=$!
sleep 20
toolkit delete-1 decommission-delete "${DEC[@]}" --decommission.snapshot-id="$SID" || fail "decommission-delete failed"
wait "$LOADER"; snap delete-after
say "   k6 across the delete: $(k6_result delete)"
say "   app across the delete: $(python3 "$REPO/infra/cutover/metrics.py" window "$OUT/m-delete-before.txt" "$OUT/m-delete-after.txt" \
  | grep -Eo '(reads_[a-z]+|scylla_share|fallback_[a-z_]+|http_5xx)=[^ ]+' | paste -sd' ' -)"
say "   PostgreSQL entitlements: $(psql "SELECT count(*) FROM entitlements") rows; $(state)"
refused "DUAL_NEW_PRIMARY while deleted" "UPDATE migration_settings SET setting_value = 'DUAL_NEW_PRIMARY' WHERE setting_key = 'entitlement-write-strategy'"
rc=0; toolkit purge-1 decommission-purge "${DEC[@]}" --decommission.snapshot-id="$SID" || rc=$?
[[ $rc == 3 ]] || fail "purge inside the retention: exit $rc, expected 3 (refused)"
say "   $(grep -o 'refused, nothing changed: .*' "$OUT/purge-1.log" | head -1)"

# 4. ---------------------------------------------------------------------------------------------------------------
toolkit restore-1 decommission-restore "${DEC[@]}" || fail "decommission-restore failed"
say "4. the way back: $(psql "SELECT count(*) FROM entitlements") rows restored; $(state)"
switch_to DUAL_NEW_PRIMARY
refused "reads to 0% after the restore" "UPDATE feature_flags SET rollout_pct = 0 WHERE flag_key = 'new-store-reads'"
toolkit reconcile-4 reconcile --reconcile.repair=true "${FAST[@]}" || fail "reconcile left differences"
say "   PostgreSQL rows of batch c at the event's version after reconcile: $(pg_has_batch "$C" "$VC") of $EVENTS"
scan scan-4 || fail "parity-scan after the restore FAILED"
reads 0 false; sleep 7
strategy DUAL_OLD_PRIMARY; strategy OLD_ONLY
window '24 hours' 'drill 5 done: the shipped value'
app_down
require_baseline
say "   back at the baseline: $(switches); $(state)"
scan scan-5-final || fail "the final parity-scan FAILED"
say "DONE: drill 5 passed"
