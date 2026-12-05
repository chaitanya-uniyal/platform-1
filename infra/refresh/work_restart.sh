#!/bin/bash
# Initiative 3a, Phase 4. work_restart.sh <cycle_id> <workers>: run `work` on a planned cycle, SIGKILL the JVM once
# 80% of its shards are DONE, then start `work` again on the same cycle: the plan's "a run fails at 80%", against the
# checkpoint table. Prints the state at the kill, the restart's RESULT and which shards resumed from a checkpoint.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
psql_() { docker exec -i infra-postgres-1 psql -U discount -d discount -At -c "$1"; }
cycle=$1; workers=$2
total=$(psql_ "SELECT count(*) FROM refresh.shards WHERE cycle_id = $cycle")
echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') cycle=$cycle shards=$total workers=$workers $(pmset -g batt | grep -o '[0-9]*%; [a-z]*')"
t0=$(date +%s)
# The JVM itself in the background, so $! is its pid (HANDBOOK, I3a Phase 3 log).
"$JAVA_HOME/bin/java" -jar "$JAR" work --work.cycle-id="$cycle" --work.workers="$workers" --spring.profiles.active=local \
  > "$out/restart_first.log" 2>&1 & first=$!
until [ "$(psql_ "SELECT count(*) FROM refresh.shards WHERE cycle_id = $cycle AND state = 'DONE'")" -ge $(( total * 8 / 10 )) ]; do
  kill -0 $first 2>/dev/null || { echo "the first run ended before 80%"; exit 1; }
  sleep 0.2
done
kill -9 $first; wait $first 2>/dev/null
kill -0 $first 2>/dev/null && { echo "the JVM is still alive"; exit 1; }
killed=$(date +%s)
echo "KILLED JVM $first at $(( killed - t0 )) s"
psql_ "SELECT 'at the kill: ' || string_agg(state || ' ' || n, ', ') FROM (SELECT state, count(*) n FROM refresh.shards WHERE cycle_id = $cycle GROUP BY state ORDER BY state) t"
psql_ "SELECT 'running at the kill: shard ' || shard_no || ' last_key ' || coalesce(last_key, '(none)') || ' of ' || users || ' users' FROM refresh.shards WHERE cycle_id = $cycle AND state = 'RUNNING' ORDER BY shard_no"
"$JAVA_HOME/bin/java" -jar "$JAR" work --work.cycle-id="$cycle" --work.workers="$workers" --spring.profiles.active=local \
  > "$out/restart_second.log" 2>&1; rc=$?
echo "RESTART exit=$rc after $(( $(date +%s) - killed )) s (whole cycle $(( $(date +%s) - t0 )) s)"
grep -h 'RESULT\|resumes after' "$out/restart_second.log" | sed -E 's/^.*(RESULT|shard [0-9]+ resumes)/\1/'
psql_ "SELECT 'resumed: shard ' || shard_no || ' attempts ' || attempts || ' epoch ' || lease_epoch || ', measured_users (restart only) ' || measured_users || ' of ' || users FROM refresh.shards WHERE cycle_id = $cycle AND attempts > 1 ORDER BY shard_no"
psql_ "SELECT 'cycle ' || c.status || ' in ' || round(extract(epoch FROM c.finished_at - c.started_at)::numeric, 1) || ' s; shards DONE ' || count(*) FILTER (WHERE s.state = 'DONE') || ' of ' || count(*) FROM refresh.cycles c JOIN refresh.shards s USING (cycle_id) WHERE cycle_id = $cycle GROUP BY c.status, c.finished_at, c.started_at"
echo "END $(date '+%H:%M:%S')"
