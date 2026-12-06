#!/bin/bash
# Initiative 3a, Phase 7. failure_run.sh <mode> <name> [arg]: one cycle with real writes (a SYNTHETIC 25% rule change)
# run by several `work` processes of 4 workers while a failure is injected, then verify_cycle.sql (no gaps, no
# duplicates). Each process names its database sessions (ApplicationName=refresh-<tag>), so the script can see them.
#   kill             SIGKILL process A at 25% of the shards DONE (start C), B at 50% (start D), C at 75%; D finishes
#   pause <seconds>  freeze process A (SIGSTOP) at a moment one of its workers is INSIDE a write transaction, for
#                    <seconds> (a worker slow but not dead: a GC pause, a hung host), then let it go on (SIGCONT)
#   expire <rounds>  every 2 s, expire every live lease of the cycle while its owner keeps working (a lease expiring
#                    on purpose): the next claimer takes the shard, two workers on one shard, the old one must be fenced
#   none             no fault: the same two processes run the cycle undisturbed (the drills' baseline time)
#   restart          restart the PostgreSQL container at 40% of the shards DONE (sweep after I3a): what the running
#                    processes do, then process C finishes the cycle
# AUDIT=1: a temporary trigger (schema lab_audit, dropped on exit) records every COMMITTED row write of entitlements,
# so "no row written twice" is counted exactly; pg_stat_user_tables' counters also count writes that rolled back.
# Output: infra/refresh/results/ (git-ignored).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
C=infra-postgres-1
psql_() { docker exec -i $C psql -U discount -d discount -At -c "$1"; }
mode=$1; name=$2; arg=${3:-}
base=$out/fail_${name}
counters() { psql_ "SELECT n_tup_ins + n_tup_upd FROM pg_stat_user_tables WHERE relname = 'entitlements'"; }
elapsed() { echo $(( $(date +%s) - t0 )); }

# 1. A SYNTHETIC rule change: rows the cycle must rewrite, and the expectation for the verifier.
docker exec -i $C psql -U discount -d discount -At -q -v action=change -v percent=25 -f - < "$here/rule_change.sql" > "$base.change" 2>&1
# Since the sweep after I3a the container has a 256 MB /dev/shm: a parallel VACUUM works (VERBOSE shows its workers).
docker exec -i $C psql -U discount -d discount -q -c "VACUUM (ANALYZE, VERBOSE) entitlements" > "$base.vacuum" 2>&1 \
  || { echo "VACUUM failed:"; tail -3 "$base.vacuum"; exit 1; }
echo "VACUUM: $(grep -o 'launched [0-9]* parallel vacuum worker[^(]*' "$base.vacuum" | head -1)"
IFS='|' read -r _ expected newer < <(grep -E '^[0-9]+\|[0-9]+\|[0-9]+$' "$base.change")
"$JAVA_HOME/bin/java" -jar "$JAR" plan --plan.shards=1000 --spring.profiles.active=local > "$base.plan" 2>&1 || { echo "plan failed"; exit 1; }
cycle=$(grep -o 'RESULT plan cycle_id=[0-9]*' "$base.plan" | grep -o '[0-9]*$')
sleep 2   # statistics of the finished sessions are flushed
before=$(counters)
if [ "${AUDIT:-0}" = 1 ]; then
  trap 'psql_ "DROP SCHEMA IF EXISTS lab_audit CASCADE" >/dev/null' EXIT   # also drops the trigger on entitlements
  docker exec -i $C psql -U discount -d discount -q -v ON_ERROR_STOP=1 <<'SQL'
CREATE SCHEMA lab_audit;
CREATE TABLE lab_audit.writes (user_id text NOT NULL, cycle_id bigint, xid xid8 NOT NULL DEFAULT pg_current_xact_id());
CREATE FUNCTION lab_audit.record() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN INSERT INTO lab_audit.writes (user_id, cycle_id) VALUES (NEW.user_id, NEW.refresh_cycle_id); RETURN NULL; END $$;
CREATE TRIGGER lab_audit_writes AFTER INSERT OR UPDATE ON entitlements FOR EACH ROW EXECUTE FUNCTION lab_audit.record();
SQL
fi
echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') mode=$mode $arg cycle=$cycle rows_to_change=$expected newer=$newer $(pmset -g batt | grep -o '[0-9]*%; [a-z ]*' | head -1)"

tags=""   # bash 3.2 (macOS): no associative arrays; process X's pid is in $pid_X
pidof_() { eval "echo \$pid_$1"; }
start() {   # the JVM itself in the background, so $! is its pid (HANDBOOK, I3a Phase 3 log)
  "$JAVA_HOME/bin/java" -jar "$JAR" work --work.cycle-id="$cycle" --work.workers=4 --spring.profiles.active=local \
    --spring.datasource.hikari.data-source-properties.ApplicationName="refresh-$1" > "$base.$1.log" 2>&1 &
  eval "pid_$1=$!"; tags="$tags $1"
  echo "  $(elapsed) s: started $1 (pid $(pidof_ "$1"))"
}
done_() { psql_ "SELECT count(*) FROM refresh.shards WHERE cycle_id = $cycle AND state = 'DONE'"; }
wait_done() { until [ "$(done_)" -ge "$1" ]; do sleep 0.2; done; }
kill9() {
  local p; p=$(pidof_ "$1")
  kill -9 "$p"; wait "$p" 2>/dev/null
  echo "  $(elapsed) s: SIGKILL $1 at $(done_) shards DONE; its live leases: $(psql_ "SELECT count(*) FROM refresh.shards WHERE cycle_id = $cycle AND state = 'RUNNING' AND lease_owner LIKE '%:$p:w%' AND lease_expires_at > clock_timestamp()")"
}

t0=$(date +%s)
case $mode in
  kill)
    start A; start B
    wait_done 250; kill9 A; start C
    wait_done 500; kill9 B; start D
    wait_done 750; kill9 C
    ;;
  pause)
    start A; start B
    wait_done 300
    tries=0
    while :; do   # stop A; keep it stopped only if a session of A is inside a batch after its upserts: it then holds
                  # the shard row (lease renewal), the write-strategy row (FOR SHARE) and the rows it wrote
      kill -STOP "$pid_A"; tries=$((tries + 1))
      [ "$(psql_ "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'refresh-A' AND backend_xid IS NOT NULL AND state = 'idle in transaction' AND query LIKE 'INSERT INTO entitlements%'")" -gt 0 ] && break
      kill -CONT "$pid_A"; sleep 0.05
      [ $tries -ge 400 ] && { echo "never caught A inside a write transaction"; break; }
    done
    echo "  $(elapsed) s: SIGSTOP A after $tries tries, $(done_) shards DONE"
    psql_ "SELECT '    A session: ' || state || ', xid ' || coalesce(backend_xid::text, '-') || ', locks ' || (SELECT count(*) FROM pg_locks l WHERE l.pid = a.pid) || ', last: ' || left(regexp_replace(query, '\s+', ' ', 'g'), 70) FROM pg_stat_activity a WHERE application_name = 'refresh-A' AND state <> 'idle'"
    psql_ "SELECT '    A holds shard ' || shard_no || ' epoch ' || lease_epoch || ' last_key ' || coalesce(last_key, '-') FROM refresh.shards WHERE cycle_id = $cycle AND state = 'RUNNING' AND lease_owner LIKE '%:$pid_A:w%'"
    frozen=$(psql_ "SELECT string_agg(shard_no::text, ',') FROM refresh.shards WHERE cycle_id = $cycle AND state = 'RUNNING' AND lease_owner LIKE '%:$pid_A:w%'")
    look() {   # what the frozen worker holds: its shards, its sessions, the write-strategy row
      psql_ "SELECT '    shard ' || shard_no || ': owner ' || CASE WHEN lease_owner LIKE '%:$pid_A:w%' THEN 'A' ELSE 'other' END || ', epoch ' || lease_epoch || ', lease expired ' || coalesce((lease_expires_at < clock_timestamp())::text, '-') || ', state ' || state FROM refresh.shards WHERE cycle_id = $cycle AND shard_no IN ($frozen) ORDER BY shard_no"
      echo "    A sessions inside a transaction: $(psql_ "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'refresh-A' AND xact_start IS NOT NULL")"
      # As a strategy switch would, waiting up to 2 s: a healthy batch holds the row FOR SHARE for milliseconds (NOWAIT
      # collided with those: HANDBOOK, I3a Phase 7 log); only a frozen holder outlasts 2 s.
      echo "    lock the write-strategy row (as a strategy switch would, lock_timeout 2 s): $(docker exec -i $C psql -U discount -d discount -At -c "SET lock_timeout = '2s'" -c "SELECT 'free' FROM migration_settings WHERE setting_key = 'entitlement-write-strategy' FOR UPDATE" 2>&1 | grep -m1 -E 'free|ERROR')"
    }
    look
    half=$(( arg / 2 )); sleep "$half"
    echo "  $(elapsed) s: A frozen ${half} s (lease ttl 10 s): $(done_) shards DONE"; look
    sleep $(( arg - half ))
    echo "  $(elapsed) s: A frozen ${arg} s: $(done_) shards DONE"; look
    echo "  $(elapsed) s: SIGCONT A"
    kill -CONT "$pid_A"
    ;;
  expire)
    start A; start B
    wait_done 100
    for r in $(seq 1 "$arg"); do
      n=$(psql_ "WITH x AS (UPDATE refresh.shards SET lease_expires_at = clock_timestamp() WHERE cycle_id = $cycle AND state = 'RUNNING' AND lease_expires_at > clock_timestamp() RETURNING 1) SELECT count(*) FROM x")
      echo "  $(elapsed) s: round $r expired $n live leases ($(done_) shards DONE)"
      sleep 2
    done
    ;;
  none)
    start A; start B
    ;;
  restart)
    start A; start B
    wait_done 400
    echo "  $(elapsed) s: docker restart $C at $(done_) shards DONE"
    docker restart $C >/dev/null
    until docker exec $C pg_isready -U discount -d discount -q 2>/dev/null; do sleep 0.5; done
    echo "  $(elapsed) s: PostgreSQL accepting connections again; $(done_) shards DONE; A alive: $(kill -0 "$pid_A" 2>/dev/null && echo yes || echo no), B alive: $(kill -0 "$pid_B" 2>/dev/null && echo yes || echo no)"
    sleep 15
    echo "  $(elapsed) s: 15 s later: $(done_) shards DONE; A alive: $(kill -0 "$pid_A" 2>/dev/null && echo yes || echo no), B alive: $(kill -0 "$pid_B" 2>/dev/null && echo yes || echo no)"
    start C
    ;;
  *) echo "mode must be kill, pause, expire, restart or none"; exit 2 ;;
esac
for t in $tags; do
  p=$(pidof_ "$t")
  if kill -0 "$p" 2>/dev/null; then wait "$p"; echo "  $(elapsed) s: $t exit=$?"; fi
done
sleep 2   # statistics of the finished sessions are flushed
written=$(( $(counters) - before ))
echo "END after $(elapsed) s; entitlement row writes counted by pg_stat_user_tables (committed AND rolled back): $written"
if [ "${AUDIT:-0}" = 1 ]; then
  psql_ "SELECT 'AUDIT committed writes ' || count(*) || ', distinct users ' || count(DISTINCT user_id) || ', users written more than once ' || (SELECT count(*) FROM (SELECT 1 FROM lab_audit.writes GROUP BY user_id HAVING count(*) > 1) d) || ', by other cycles ' || count(*) FILTER (WHERE cycle_id IS DISTINCT FROM $cycle) || ', transactions ' || count(DISTINCT xid) FROM lab_audit.writes"
  echo "AUDIT rolled-back writes (counters - committed): $(( written - $(psql_ "SELECT count(*) FROM lab_audit.writes") ))"
  written=$(psql_ "SELECT count(*) FROM lab_audit.writes")   # the exact count of committed writes for the verifier
fi
for t in $tags; do
  grep -h 'RESULT' "$base.$t.log" | sed -E "s/^.*RESULT work/RESULT $t/; s/ throttle_max.*//"
  grep -c 'dropped:\|lease was lost before completion' "$base.$t.log" | sed "s/^/  $t leases lost (log lines): /"
done
psql_ "SELECT 'shards: ' || count(*) || ', attempts > 1: ' || count(*) FILTER (WHERE attempts > 1) || ', max epoch ' || max(lease_epoch) || ', sum measured_users ' || sum(measured_users) FROM refresh.shards WHERE cycle_id = $cycle"
docker exec -i $C psql -U discount -d discount -At -v cycle="$cycle" -v expected="$expected" -v written="$written" \
  -v newer="$newer" -f - < "$here/verify_cycle.sql"
