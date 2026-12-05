#!/bin/bash
# Initiative 3a, Phase 8. rollout_run.sh <name>: the rollout the plan describes, on the full SYNTHETIC data set:
#   1. a SYNTHETIC 25% rule change, then a DRY RUN of everyone: it must count exactly the rows that differ from the
#      history and write nothing (verify_cycle.sql, DRY_RUN expectations; entitlements' write counters unchanged)
#   2. the OLD JOB (the fallback) rewrites everyone; then a DRY RUN must find 0 rows to change: the new pipeline's
#      output equals the old job's for every user
#   3. a second 25% rule change, a real cycle on a SLICE of 50,000 users (1%), verified within the slice and with the
#      rest untouched; then a real cycle on everyone, verified
# Every cycle runs with 8 workers in one process. Nothing rolls back here, so pg_stat_user_tables' write counters are
# exact (I3a Phase 7: they also count rolled-back writes). Output: infra/refresh/results/ (git-ignored).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
SLICE_FROM=${SLICE_FROM:-usr-1000000}; SLICE_TO=${SLICE_TO:-usr-1050000}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
C=infra-postgres-1
name=$1; base=$out/rollout_${name}
psql_() { docker exec -i $C psql -U discount -d discount -At -c "$1"; }
java_() { "$JAVA_HOME/bin/java" -jar "$JAR" "$@" --spring.profiles.active=local; }
counters() { sleep 1; psql_ "SELECT n_tup_ins + n_tup_upd FROM pg_stat_user_tables WHERE relname = 'entitlements'"; }
now() { date '+%H:%M:%S'; }
# Rows that differ from their history, and rows newer than it, within [from, to) (empty = unbounded): the rule of
# verify_cycle.sql, before a cycle.
differs() {
  local w="TRUE"
  [ -n "$1" ] && w="$w AND user_id >= '$1'"; [ -n "$2" ] && w="$w AND user_id < '$2'"
  psql_ "WITH i AS (SELECT user_id, count(*) FILTER (WHERE status IN ('PLACED', 'REFUNDED')) AS countable,
                           max(state_version) AS version FROM refresh.order_history WHERE $w GROUP BY user_id)
         SELECT count(*) FILTER (WHERE e.user_id IS NULL OR e.version < i.version
                    OR (e.version = i.version AND (e.first_order_eligible, e.repeat_tier) IS DISTINCT FROM
                        (i.countable = 0, CASE WHEN i.countable = 0 THEN 'NONE' WHEN i.countable < 3 THEN 'BRONZE'
                                               WHEN i.countable < 10 THEN 'SILVER' ELSE 'GOLD' END)))
                || '|' || count(*) FILTER (WHERE e.version > i.version)
         FROM i LEFT JOIN entitlements e USING (user_id)"
}
rule_change() {
  docker exec -i $C psql -U discount -d discount -At -q -v action=change -v percent=25 -f - < "$here/rule_change.sql" > "$base.change$1" 2>&1
  docker exec -i $C psql -U discount -d discount -q -c "SET max_parallel_maintenance_workers = 0" -c "VACUUM (ANALYZE) entitlements"
  echo "$(now) rule change $1: $(grep -E '^[0-9]+\|[0-9]+\|[0-9]+$' "$base.change$1") (users|differ|newer)"
}
# cycle <tag> <shards> <plan args...>: plan, work with 8 workers, verify; prints the RESULT lines and the verdict.
cycle() {
  local tag=$1 shards=$2; shift 2
  local from="" to="" a
  for a in "$@"; do case $a in --plan.from-key=*) from=${a#*=};; --plan.to-key=*) to=${a#*=};; esac; done
  local exp; exp=$(differs "$from" "$to"); local expected=${exp%|*} newer=${exp#*|}
  java_ plan --plan.shards="$shards" "$@" > "$base.$tag.plan" 2>&1 || { echo "plan $tag failed"; exit 1; }
  local id; id=$(grep -o 'RESULT plan cycle_id=[0-9]*' "$base.$tag.plan" | grep -o '[0-9]*$')
  local before; before=$(counters)
  local t0; t0=$(date +%s)
  java_ work --work.cycle-id="$id" --work.workers=8 > "$base.$tag.work" 2>&1; local rc=$?
  local secs=$(( $(date +%s) - t0 ))
  local written=$(( $(counters) - before ))
  echo "$(now) $tag: cycle $id exit $rc in ${secs} s; expected $expected newer $newer; committed row writes $written"
  grep -o 'RESULT plan .*' "$base.$tag.plan" | cut -c1-200
  grep -o 'RESULT work .*' "$base.$tag.work"
  docker exec -i $C psql -U discount -d discount -At -v cycle="$id" -v expected="$expected" -v written="$written" \
    -v newer="$newer" -f - < "$here/verify_cycle.sql" | tee "$base.$tag.verify" | sed 's/^/  /'
}

echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') rollout $name jar=$JAR $(pmset -g batt | grep -o '[0-9]*%; [a-z ]*' | head -1)"
rule_change 1
cycle dry1 1000 --plan.dry-run=true

echo "$(now) old job (the fallback): every user rewritten"
before=$(counters); t0=$(date +%s)
java_ old-job > "$base.oldjob" 2>&1; rc=$?
echo "$(now) old job exit $rc in $(( $(date +%s) - t0 )) s; row writes $(( $(counters) - before ))"
grep -o 'RESULT old-job .*' "$base.oldjob"
cycle dry2 1000 --plan.dry-run=true

rule_change 2
cycle slice 10 --plan.from-key="$SLICE_FROM" --plan.to-key="$SLICE_TO"
cycle everyone 1000
echo "END $(date '+%Y-%m-%d %H:%M:%S %Z')"
