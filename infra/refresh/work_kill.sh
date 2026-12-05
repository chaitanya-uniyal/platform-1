#!/bin/bash
# Initiative 3a, Phase 3. work_kill.sh <shards>: plan a COST cycle, start TWO `work` processes of 4 workers each on it,
# SIGKILL the first once half the shards are completed, and let the second finish. The killed process's leases must
# expire (work.lease-ttl, 10 s) and be taken over; every shard must end completed, every user processed.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
psql_() { docker exec -i infra-postgres-1 psql -U discount -d discount -At -c "$1"; }
run() { "$JAVA_HOME/bin/java" -jar "$JAR" "$@" --spring.profiles.active=local; }
run plan --plan.shards="$1" > "$out/kill_plan.log" 2>&1 || { echo "plan failed"; exit 1; }
cycle=$(grep -o 'RESULT plan cycle_id=[0-9]*' "$out/kill_plan.log" | grep -o '[0-9]*$')
echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') cycle=$cycle shards=$1 $(pmset -g batt | grep -o '[0-9]*%; [a-z]*')"
t0=$(date +%s)
# java itself in the background (not the run function): $! must be the JVM's pid, or kill -9 hits a subshell and the
# JVM runs on (HANDBOOK, I3a Phase 3 log).
"$JAVA_HOME/bin/java" -jar "$JAR" work --work.cycle-id="$cycle" --work.workers=4 --spring.profiles.active=local \
  > "$out/kill_victim.log" 2>&1 & victim=$!
"$JAVA_HOME/bin/java" -jar "$JAR" work --work.cycle-id="$cycle" --work.workers=4 --spring.profiles.active=local \
  > "$out/kill_survivor.log" 2>&1 & survivor=$!
half=$(( $1 / 2 ))
until [ "$(psql_ "SELECT count(completed_at) FROM refresh.shards WHERE cycle_id = $cycle")" -ge "$half" ]; do sleep 0.2; done
kill -9 $victim; wait $victim 2>/dev/null
kill -0 $victim 2>/dev/null && { echo "the victim JVM is still alive"; exit 1; }
echo "KILLED JVM $victim at $(( $(date +%s) - t0 )) s; at that moment:"
psql_ "SELECT 'completed ' || count(completed_at) || ', leased by the victim ' || count(*) FILTER (WHERE lease_expires_at IS NOT NULL AND lease_owner LIKE '%:$victim:w%') FROM refresh.shards WHERE cycle_id = $cycle"
wait $survivor; rc=$?; echo "SURVIVOR exit=$rc after $(( $(date +%s) - t0 )) s"
grep -h 'RESULT' "$out/kill_survivor.log" | sed -E 's/^.*RESULT/RESULT/'
psql_ "SELECT 'cycle ' || status || ', shards ' || count(*) || ', completed ' || count(completed_at) || ', users ' || sum(measured_users) || ', attempts>1: ' || count(*) FILTER (WHERE attempts > 1) || ', completed by the victim: ' || count(*) FILTER (WHERE completed_by LIKE '%:$victim:w%') FROM refresh.shards JOIN refresh.cycles USING (cycle_id) WHERE cycle_id = $cycle GROUP BY status"
psql_ "SELECT 'taken over: shard ' || shard_no || ' attempts ' || attempts || ' epoch ' || lease_epoch || ' completed_by ' || completed_by FROM refresh.shards WHERE cycle_id = $cycle AND attempts > 1 ORDER BY shard_no"
echo "END $(date '+%H:%M:%S')"
