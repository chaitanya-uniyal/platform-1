#!/bin/bash
# Initiative 3a, Phase 5. cycle_run.sh <workers> <name>: plan a fresh 1,000-shard COST cycle and run it with <workers>
# workers in one process, with PostgreSQL's WAL position and the entitlements tuple counters before and after: what
# one cycle costs the store. Prints the RESULT line, WAL, row changes, and the rows the cycle stamped.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
psql_() { docker exec -i infra-postgres-1 psql -U discount -d discount -At -c "$1"; }
stats() { psql_ "SELECT pg_current_wal_lsn(), n_tup_ins, n_tup_upd, n_tup_hot_upd, n_dead_tup FROM pg_stat_user_tables WHERE relname = 'entitlements'"; }
workers=$1; name=$2
"$JAVA_HOME/bin/java" -jar "$JAR" plan --plan.shards=1000 --spring.profiles.active=local > "$out/cycle_${name}_plan.log" 2>&1 || { echo "plan failed"; exit 1; }
cycle=$(grep -o 'RESULT plan cycle_id=[0-9]*' "$out/cycle_${name}_plan.log" | grep -o '[0-9]*$')
echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') cycle=$cycle workers=$workers $(pmset -g batt | grep -o '[0-9]*%; [a-z]*')"
B=$(stats); echo "BEFORE lsn|ins|upd|hot_upd|dead = $B"
"$JAVA_HOME/bin/java" -jar "$JAR" work --work.cycle-id="$cycle" --work.workers="$workers" --spring.profiles.active=local \
  > "$out/cycle_${name}_work.log" 2>&1; echo "exit=$?"
sleep 1   # the statistics collector reports a moment after the commits
A=$(stats); echo "AFTER  lsn|ins|upd|hot_upd|dead = $A"
grep -h 'RESULT' "$out/cycle_${name}_work.log" | sed -E 's/^.*RESULT/RESULT/'
psql_ "SELECT 'WAL ' || pg_size_pretty(pg_wal_lsn_diff('${A%%|*}', '${B%%|*}'))"
psql_ "SELECT 'rows stamped with cycle $cycle: ' || count(*) FROM entitlements WHERE refresh_cycle_id = $cycle"
psql_ "SELECT 'cycle ' || status || ' in ' || round(extract(epoch FROM finished_at - started_at)::numeric, 1) || ' s' FROM refresh.cycles WHERE cycle_id = $cycle"
