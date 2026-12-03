#!/usr/bin/env bash
# Drill 3 (Initiative 2, Phase 8). Plan: "corrupt a handful of rows in the new store and confirm the parity checker
# finds exactly those rows". Then: what the repair tools do with corrupt rows, and how the stores are made equal again.
#   eval "$(infra/drills/build.sh <dir>)"; infra/drills/corrupt_rows.sh <run>
#
#   0. The stores are equal: parity-scan PASS. Strategy OLD_ONLY (PostgreSQL is the source of truth).
#   1. Ten rows of ScyllaDB are corrupted the way a buggy writer or a hand-typed cqlsh fix would do it: plain CQL with
#      no USING TIMESTAMP, so the cells and tombstones carry the server clock (about 1.7e15 microseconds, above every
#      version). Seven random PostgreSQL users (md5 order seeded by the run name):
#        3 x same version, different content (repeat_tier / first_order_eligible / updated_at)
#        1 x version lowered, 1 x version raised, 2 x row deleted
#      plus 3 rows that exist only in ScyllaDB (new IDs drill8-<run>-stray-N; never reuse them: tombstones stay).
#   2. parity-scan must FAIL and report exactly those 10 users, each in the class its corruption implies.
#   3. reconcile --reconcile.repair=true, as an operator would run it next. Its report, then each user's rows in both
#      stores: what it repaired, what it could not, and whether it changed PostgreSQL.
#   4. Rebuild: ScyllaDB is derived data while PostgreSQL is the source of truth, so it is truncated (data AND
#      tombstones) and backfilled again; PostgreSQL rows that step 3 changed are restored from step 1's copy first.
#      parity-scan must PASS.
# Needs: postgres, scylla running; the baseline switches. Output: infra/drills/results/corrupt/<run>/ (git-ignored).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
RUN="${1:?usage: corrupt_rows.sh <run>}"
drill_init corrupt "$RUN"
require_baseline
STRAY="drill8-$RUN-stray"

row_pg() { psql "SELECT user_id || ' ' || first_order_eligible || ' ' || repeat_tier || ' ' || version || ' ' || updated_at FROM entitlements WHERE user_id = '$1'"; }
row_cql() { cql "SELECT user_id, first_order_eligible, repeat_tier, version, updated_at, writetime(version) AS wt_version, writetime(repeat_tier) AS wt_tier FROM discount.entitlements WHERE user_id = '$1';" | sed -n 4p | tr -s ' '; }
show() {   # show <label> : both stores for every corrupted user
  for u in $(cut -d' ' -f1 "$OUT/injected.txt"); do
    echo "$1 $u | pg: $(row_pg "$u") | scylla: $(row_cql "$u")"
  done > "$OUT/rows-$1.txt"
}

# 0. ---------------------------------------------------------------------------------------------------------------
scan scan-0-gate || fail "the stores are not equal before the drill (see $OUT/scan-0-gate.log)"

# 1. ---------------------------------------------------------------------------------------------------------------
psql "SELECT user_id FROM entitlements ORDER BY md5(user_id || '$RUN') LIMIT 7" > "$OUT/users.txt"
U=(); while read -r u; do U+=("$u"); done < "$OUT/users.txt"
psql "COPY (SELECT * FROM entitlements WHERE user_id IN ($(sed "s/.*/'&'/" "$OUT/users.txt" | paste -sd, -))) TO STDOUT" > "$OUT/postgres-before.tsv"
v() { psql "SELECT version FROM entitlements WHERE user_id = '$1'"; }
tier() { psql "SELECT repeat_tier FROM entitlements WHERE user_id = '$1'"; }
other_tier=$([[ "$(tier "${U[0]}")" == GOLD ]] && echo NONE || echo GOLD)
flag=$(psql "SELECT (NOT first_order_eligible)::text FROM entitlements WHERE user_id = '${U[1]}'")
cql "UPDATE discount.entitlements SET repeat_tier = '$other_tier' WHERE user_id = '${U[0]}';"
cql "UPDATE discount.entitlements SET first_order_eligible = $flag WHERE user_id = '${U[1]}';"
cql "UPDATE discount.entitlements SET updated_at = '2020-01-01 00:00:00+0000' WHERE user_id = '${U[2]}';"
cql "UPDATE discount.entitlements SET version = $(( $(v "${U[3]}") - 1 )) WHERE user_id = '${U[3]}';"
cql "UPDATE discount.entitlements SET version = $(( $(v "${U[4]}") + 1000 )) WHERE user_id = '${U[4]}';"
cql "DELETE FROM discount.entitlements WHERE user_id = '${U[5]}';"
cql "DELETE FROM discount.entitlements WHERE user_id = '${U[6]}';"
for i in 1 2 3; do
  cql "INSERT INTO discount.entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at) VALUES ('$STRAY-$i', true, 'NONE', 1, '2026-12-02 12:00:00+0000');"
done
{
  echo "${U[0]} same_version_different"; echo "${U[1]} same_version_different"; echo "${U[2]} same_version_different"
  # A lowered version below 1 is not a valid entitlement at all (run-1 drew a version-1 user): INVALID_IN_NEW.
  if [[ $(( $(v "${U[3]}") - 1 )) -ge 1 ]]; then echo "${U[3]} stale_in_new"; else echo "${U[3]} invalid_in_new"; fi
  echo "${U[4]} newer_in_new"; echo "${U[5]} missing_in_new"; echo "${U[6]} missing_in_new"
  for i in 1 2 3; do echo "$STRAY-$i missing_in_old"; done
} | sort > "$OUT/injected.txt"
say "1. corrupted 10 rows in ScyllaDB (plain CQL, server-clock timestamps):"
sed 's/^/  /' "$OUT/injected.txt" | tee -a "$OUT/drill.txt"
show corrupted
say "1. cell timestamps now, e.g. ${U[3]}: $(row_cql "${U[3]}" | awk -F'|' '{print "writetime(version)=" $6}') (a real write uses its version, $(v "${U[3]}"))"

# 2. ---------------------------------------------------------------------------------------------------------------
rc=0; scan scan-1-corrupt || rc=$?
say "2. parity-scan exit $rc (1 = FAIL expected)"
if diff "$OUT/injected.txt" "$OUT/scan-1-corrupt-found.txt" > "$OUT/scan-diff.txt"; then
  say "2. FOUND EXACTLY the 10 corrupted rows, each in its expected class"
else
  say "2. NOT exactly the corrupted rows (diff in scan-diff.txt):"; sed 's/^/  /' "$OUT/scan-diff.txt" | tee -a "$OUT/drill.txt"
fi

# 3. ---------------------------------------------------------------------------------------------------------------
toolkit reconcile reconcile --reconcile.repair=true --backfill.rows-per-second=1000000 || true
grep -E "repair did not take|not repaired|different content" "$OUT/reconcile.log" | sed -E 's/^.*(WARN|INFO) [0-9]+ --- \[[^]]*\] \[[^]]*\] \[[^]]*\] [^:]+: //' \
  | cut -c1-260 | tee -a "$OUT/drill.txt" || true
show reconciled
say "3. after reconcile, per user (pg | scylla):"; sed 's/^/  /' "$OUT/rows-reconciled.txt" | cut -c1-300 | tee -a "$OUT/drill.txt"
changed=0
while IFS=$'\t' read -r user flag tier version updated; do
  now=$(psql "SELECT version FROM entitlements WHERE user_id = '$user'")
  if [[ "$now" != "$version" ]]; then
    say "3. PostgreSQL CHANGED by reconcile: $user version $version -> $now"; changed=$((changed+1))
  fi
done < "$OUT/postgres-before.tsv"
say "3. PostgreSQL rows changed by reconcile: $changed"
rc=0; scan scan-2-reconciled || rc=$?
say "3. parity-scan after reconcile: exit $rc; still reported: $(paste -sd' ' "$OUT/scan-2-reconciled-found.txt")"

# 4. ---------------------------------------------------------------------------------------------------------------
if [[ $changed -gt 0 ]]; then
  docker exec -i infra-postgres-1 psql -U discount -d discount -v ON_ERROR_STOP=1 -q \
    -c "CREATE TEMP TABLE before (LIKE entitlements)" -c "COPY before FROM STDIN" \
    -c "UPDATE entitlements e SET first_order_eligible = b.first_order_eligible, repeat_tier = b.repeat_tier, version = b.version, updated_at = b.updated_at FROM before b WHERE e.user_id = b.user_id AND e.version <> b.version" \
    < "$OUT/postgres-before.tsv"
  say "4. PostgreSQL restored from the copy taken before the corruption ($changed rows)"
fi
cql "TRUNCATE discount.entitlements;"
cql "DELETE FROM discount.backfill_checkpoint WHERE job_id = 'drill8-$RUN-rebuild' IF EXISTS;" > /dev/null
say "4. ScyllaDB entitlements TRUNCATED (data and tombstones); rebuilding from PostgreSQL"
T=$(now)
toolkit rebuild backfill --backfill.job-id="drill8-$RUN-rebuild" --backfill.rows-per-second=1000000000 || fail "the rebuild failed"
say "4. rebuilt in $(since "$T") s"
rc=0; scan scan-3-final || rc=$?
say "4. final parity-scan exit $rc (0 = PASS)"
say "done: $(switches)"
