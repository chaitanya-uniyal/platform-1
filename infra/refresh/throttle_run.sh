#!/bin/bash
# Initiative 3a, Phase 6. throttle_run.sh <workers> <name> <probe-seconds> [work args...]: what one cycle does to the
# store's readers. Plans a fresh 1,000-shard COST cycle, starts the Phase 1 read probe (pgbench inside the postgres
# container: 4 clients, a fixed 1,000 point reads/s of entitlements, latency from each read's SCHEDULED start), waits
# 20 s (the idle window), runs the cycle with <workers> workers and the extra work args (for example
# --throttle.max-rows-per-second=20000), and reports read latency before / during / after the cycle and per 10 s
# during it, with the cycle's RESULT line, WAL and the throttle's rate changes. <probe-seconds> must cover 20 s + the
# cycle; the script says so if it did not. SLOW_STORE="<delay-s> <duration-s> <cpus>" limits the postgres container's
# CPUs during the cycle (slow_store.sh). Output: infra/refresh/results/ (git-ignored).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
C=infra-postgres-1
psql_() { docker exec -i $C psql -U discount -d discount -At -c "$1"; }
stats() { psql_ "SELECT pg_current_wal_lsn(), n_tup_ins, n_tup_upd, n_tup_hot_upd, n_dead_tup FROM pg_stat_user_tables WHERE relname = 'entitlements'"; }
now_() { docker exec $C date +%s.%N; }   # the probe's clock (pgbench's log uses the container's clock)
workers=$1; name=$2; probe_secs=$3; shift 3
"$JAVA_HOME/bin/java" -jar "$JAR" plan --plan.shards=1000 --spring.profiles.active=local > "$out/throttle_${name}_plan.log" 2>&1 || { echo "plan failed"; exit 1; }
cycle=$(grep -o 'RESULT plan cycle_id=[0-9]*' "$out/throttle_${name}_plan.log" | grep -o '[0-9]*$')
echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') cycle=$cycle workers=$workers args=[$*] $(pmset -g batt | grep -o '[0-9]*%; [a-z ]*' | head -1)"
docker cp "$here/probe.sql" $C:/tmp/probe.sql >/dev/null
docker exec $C sh -c "rm -f /tmp/thr_$name*"
docker exec $C sh -c "cd /tmp && pgbench -n -h localhost -U discount -f /tmp/probe.sql -c 4 -j 2 -R 1000 -T $probe_secs -l --log-prefix=thr_$name discount" > "$out/throttle_${name}_pgbench.txt" 2>&1 &
probe=$!
sleep 20
B=$(stats); echo "BEFORE lsn|ins|upd|hot_upd|dead = $B"
t0=$(now_)
slow=
if [ -n "${SLOW_STORE:-}" ]; then   # SLOW_STORE="<delay-s> <duration-s> <cpus>": a degraded store during the cycle
  # shellcheck disable=SC2086
  "$here/slow_store.sh" $SLOW_STORE > "$out/throttle_${name}_slow.log" 2>&1 &
  slow=$!
fi
"$JAVA_HOME/bin/java" -jar "$JAR" work --work.cycle-id="$cycle" --work.workers="$workers" --spring.profiles.active=local "$@" \
  > "$out/throttle_${name}_work.log" 2>&1; echo "exit=$?"
t1=$(now_)
[ -n "$slow" ] && { wait "$slow"; cat "$out/throttle_${name}_slow.log"; }
A=$(stats); echo "AFTER  lsn|ins|upd|hot_upd|dead = $A"
wait $probe
grep -h 'RESULT' "$out/throttle_${name}_work.log" | sed -E 's/^.*RESULT/RESULT/'
psql_ "SELECT 'WAL ' || pg_size_pretty(pg_wal_lsn_diff('${A%%|*}', '${B%%|*}'))"
psql_ "SELECT 'rows stamped with cycle $cycle: ' || count(*) FROM entitlements WHERE refresh_cycle_id = $cycle"
psql_ "SELECT 'cycle ' || status || ' in ' || round(extract(epoch FROM finished_at - started_at)::numeric, 1) || ' s' FROM refresh.cycles WHERE cycle_id = $cycle"
grep -h -E 'throttle' "$out/throttle_${name}_work.log" | sed -E 's/^[^ ]* //' | head -60
docker exec $C sh -c "cat /tmp/thr_$name*" > "$out/throttle_${name}_probe.log"
python3 - "$out/throttle_${name}_probe.log" "$t0" "$t1" "$name" "$out/throttle_${name}_slow.log" <<'PY'
import os, re, sys
rows = []
for line in open(sys.argv[1]):
    f = line.split()
    rows.append((int(f[4]) + int(f[5]) / 1e6, int(f[2]) / 1000.0))   # completion time (s), latency (ms)
t0, t1, name = float(sys.argv[2]), float(sys.argv[3]), sys.argv[4]
if os.path.exists(sys.argv[5]) and os.path.getmtime(sys.argv[5]) >= t0 - 5:
    for line in open(sys.argv[5]):
        m = re.match(r"SLOW_STORE (.*) at ([0-9.]+)", line)
        if m:
            print("SLOW_STORE %s at %.1f s into the cycle" % (m.group(1), float(m.group(2)) - t0))
def show(label, lat):
    if not lat:
        print("PROBE %s %-8s reads=0" % (name, label)); return
    v = sorted(lat); p = lambda q: v[min(len(v) - 1, int(q * len(v)))]
    print("PROBE %s %-8s reads=%6d p50_ms=%.3f p99_ms=%.3f p999_ms=%.3f max_ms=%.3f"
          % (name, label, len(v), p(.5), p(.99), p(.999), v[-1]))
show("before", [l for t, l in rows if t < t0])
show("during", [l for t, l in rows if t0 <= t <= t1])
show("after", [l for t, l in rows if t > t1])
if rows and max(t for t, _ in rows) < t1:
    print("WARNING: the probe ended before the cycle; use a longer <probe-seconds>")
w = 0
while t0 + 10 * w < t1:
    lat = sorted(l for t, l in rows if t0 + 10 * w <= t < min(t1, t0 + 10 * (w + 1)))
    if lat:
        print("  window %3d-%3d s reads=%5d p50_ms=%.3f p99_ms=%.3f max_ms=%.3f"
              % (10 * w, 10 * (w + 1), len(lat), lat[len(lat) // 2], lat[min(len(lat) - 1, int(.99 * len(lat)))], lat[-1]))
    w += 1
PY
echo "END $(date '+%H:%M:%S')"
