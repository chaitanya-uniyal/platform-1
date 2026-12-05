#!/bin/bash
# Initiative 3a, Phase 8. alert_drill.sh: does RefreshShardsFailed fire AFTER the work process has exited, and clear
# after a retry? Plans a cycle, marks one shard FAILED (a SYNTHETIC poison shard, 3 failures, as WorkCommandIT does),
# runs work (exit 1, the outcome pushed with failed=1), waits, reads Prometheus's alerts; then work --retry-failed
# (exit 0, pushed failed=0), waits, reads them again. Needs the Compose profile load (pushgateway, prometheus).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
WAIT=${WAIT:-20}   # Prometheus scrapes and evaluates every 5 s
java_() { "$JAVA_HOME/bin/java" -jar "$JAR" "$@" --spring.profiles.active=local; }
psql_() { docker exec -i infra-postgres-1 psql -U discount -d discount -At -c "$1"; }
alerts() {
  curl -s 127.0.0.1:9090/api/v1/alerts | python3 -c "import json, sys
a = [x for x in json.load(sys.stdin)['data']['alerts'] if x['labels']['alertname'].startswith('Refresh')]
print(', '.join(f\"{x['labels']['alertname']} {x['state']} value={x['value']}\" for x in a) or 'no Refresh alert')"
}
pushed() { curl -s 127.0.0.1:9091/metrics | grep -E '^refresh_cycle_(shards\{.*failed|id)' | tr '\n' ' '; }
echo "$(date '+%H:%M:%S') before: $(alerts)"
cycle=$(java_ plan --plan.shards=1000 | grep -o 'RESULT plan cycle_id=[0-9]*' | grep -o '[0-9]*$')
[ -n "$cycle" ] || { echo "plan failed"; exit 1; }
psql_ "UPDATE refresh.shards SET state = 'FAILED', failures = 3, failed_at = now(),
       last_error = 'SYNTHETIC poison shard (alert drill)' WHERE cycle_id = $cycle AND shard_no = 5" >/dev/null
java_ work --work.cycle-id="$cycle" > $out/alert_drill_work1.log 2>&1; rc=$?
echo "$(date '+%H:%M:%S') work cycle $cycle exit $rc: $(grep -o 'shard 5 is FAILED[^(]*' $out/alert_drill_work1.log)"
echo "  pushed: $(pushed)"
sleep "$WAIT"; echo "$(date '+%H:%M:%S') ${WAIT} s after the exit: $(alerts)"
java_ work --work.cycle-id="$cycle" --work.retry-failed=true > $out/alert_drill_work2.log 2>&1; rc=$?
echo "$(date '+%H:%M:%S') retry exit $rc: $(grep -o 'retry-failed: [^)]*PENDING' $out/alert_drill_work2.log)"
echo "  pushed: $(pushed)"
sleep "$WAIT"; echo "$(date '+%H:%M:%S') ${WAIT} s after the retry: $(alerts)"
