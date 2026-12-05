#!/bin/bash
# Initiative 3a, Phase 1. old_job_run.sh <name>: one full old-job run on the local stack, with PostgreSQL's WAL
# position and the entitlements tuple counters before and after, and probe.sh (60 s) starting 20 s into the run.
# JAR defaults to this checkout's refresh-pipeline jar (build it first: mvn -B -q -pl refresh-pipeline -am package -DskipTests).
set -uo pipefail
name=$1; here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
psql_() { docker exec -i infra-postgres-1 psql -U discount -d discount -At -c "$1"; }
stats() { psql_ "SELECT pg_current_wal_lsn(), n_tup_ins, n_tup_upd, n_tup_hot_upd, n_dead_tup FROM pg_stat_user_tables WHERE relname = 'entitlements'"; }
echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') commit=$(git -C "$(dirname "$JAR")" rev-parse --short HEAD) $(pmset -g batt | grep -o '[0-9]*%; [a-z]*')"
B=$(stats); echo "BEFORE lsn|ins|upd|hot_upd|dead = $B"
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
/usr/bin/time -p "$JAVA_HOME/bin/java" -jar "$JAR" old-job --spring.profiles.active=local > "$out/job_$name.log" 2>&1 &
job=$!
sleep 20
"$here/probe.sh" "during_$name" 60
wait $job; echo "JOB exit=$?"
A=$(stats); echo "AFTER  lsn|ins|upd|hot_upd|dead = $A"
psql_ "SELECT pg_size_pretty(pg_wal_lsn_diff('${A%%|*}', '${B%%|*}')) AS wal"
grep -E "old-job: |RESULT|ERROR|^real" "$out/job_$name.log" | sed -E 's/^.*(old-job: |RESULT)/\1/'
echo "END $(date '+%H:%M:%S')"
