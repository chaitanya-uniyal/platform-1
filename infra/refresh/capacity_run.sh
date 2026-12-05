#!/bin/bash
# Initiative 3a, Phase 8. capacity_run.sh <name> <unchanged|changed> <workers...>: one full cycle (1,000 COST shards,
# 5,000,000 SYNTHETIC users) per worker count, in one process, and where its time went:
#   unchanged  the rows already equal the history: the cycle reads and compares everyone and writes nothing (the read side)
#   changed    a SYNTHETIC 25% rule change first (about 1.24 million rows to rewrite, then VACUUM): the write side
# Extra work arguments in WORK_ARGS (for example the unthrottled store: WORK_ARGS="--throttle.adaptive=false
# --throttle.max-rows-per-second=1000000"). Per run: wall time, users/s, rows changed and rows/s; the postgres
# container's CPU (cgroup usage_usec, exact) and the work JVM's CPU (/usr/bin/time) as average cores busy; WAL bytes;
# the plan's time; and every 200 ms what the database sessions of the cycle are doing (pg_stat_activity: on CPU or
# waiting on what), as shares. IN_DOCKER=1 runs the work JVM in a container on the Compose network (the same jar,
# connected straight to postgres:5432) instead of on the host through Docker Desktop's port forwarding; its CPU then
# comes from the container's cgroup, and it shares the Docker VM's 10 CPUs with postgres. STORE_CPUSET=1-4 pins the
# postgres container to those CPUs for the runs (docker update; Compose pins it to 1-2, two cores, since I1 Phase 8)
# and restores the previous cpuset on exit. Output:
# infra/refresh/results/ (git-ignored).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
C=infra-postgres-1
psql_() { docker exec -i $C psql -U discount -d discount -At -c "$1"; }
pg_cpu_us() { docker exec $C sh -c "grep usage_usec /sys/fs/cgroup/cpu.stat" | awk '{print $2}'; }
name=$1; kind=$2; shift 2
if [ -n "${STORE_CPUSET:-}" ]; then
  was=$(docker inspect $C --format '{{.HostConfig.CpusetCpus}}')
  trap 'docker update --cpuset-cpus "$was" $C >/dev/null && echo "postgres cpuset restored to $was"' EXIT
  docker update --cpuset-cpus "$STORE_CPUSET" $C >/dev/null
fi
echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') capacity $name kind=$kind workers=[$*] work_args=[${WORK_ARGS:-}] in_docker=${IN_DOCKER:-0} postgres_cpuset=$(docker inspect $C --format '{{.HostConfig.CpusetCpus}}') $(pmset -g batt | grep -o '[0-9]*%; [a-z ]*' | head -1)"
for w in "$@"; do
  base=$out/cap_${name}_${kind}_w$w
  if [ "$kind" = changed ]; then
    docker exec -i $C psql -U discount -d discount -At -q -v action=change -v percent=25 -f - < "$here/rule_change.sql" > "$base.change" 2>&1
    docker exec -i $C psql -U discount -d discount -q -c "SET max_parallel_maintenance_workers = 0" -c "VACUUM (ANALYZE) entitlements"
  fi
  "$JAVA_HOME/bin/java" -jar "$JAR" plan --plan.shards=1000 --spring.profiles.active=local > "$base.plan" 2>&1 || { echo "plan failed"; exit 1; }
  cycle=$(grep -o 'RESULT plan cycle_id=[0-9]*' "$base.plan" | grep -o '[0-9]*$')
  plan_ms=$(grep -o 'plan_ms=[0-9]*' "$base.plan" | grep -o '[0-9]*$')
  pool=$(( 3 * w > 24 ? 3 * w : 24 ))
  sleep 1
  lsn0=$(psql_ "SELECT pg_current_wal_lsn()"); cpu0=$(pg_cpu_us); t0=$(python3 -c 'import time;print(time.time())')
  if [ "${IN_DOCKER:-0}" = 1 ]; then
    docker run --rm --network infra_default -v "$JAR:/app.jar:ro" eclipse-temurin:21.0.8_9-jre-noble sh -c \
      "java -jar /app.jar work --work.cycle-id=$cycle --work.workers=$w --spring.datasource.hikari.maximum-pool-size=$pool \
       --spring.datasource.url=jdbc:postgresql://postgres:5432/discount --spring.datasource.username=discount \
       --spring.datasource.password=discount --refresh.metrics.port=-1 --refresh.metrics.pushgateway=http://pushgateway:9091 \
       --spring.datasource.hikari.data-source-properties.ApplicationName=refresh-cap ${WORK_ARGS:-}; rc=\$?; \
       grep usage_usec /sys/fs/cgroup/cpu.stat; exit \$rc" > "$base.work" 2>&1 &
  else
    # shellcheck disable=SC2086
    /usr/bin/time -p "$JAVA_HOME/bin/java" -jar "$JAR" work --work.cycle-id="$cycle" --work.workers="$w" \
      --spring.datasource.hikari.maximum-pool-size=$pool --spring.profiles.active=local \
      --spring.datasource.hikari.data-source-properties.ApplicationName=refresh-cap ${WORK_ARGS:-} > "$base.work" 2>&1 &
  fi
  pid=$!
  : > "$base.waits"
  while kill -0 $pid 2>/dev/null; do
    psql_ "SELECT replace(state, ' ', '_') || '|' || coalesce(wait_event_type, 'CPU') || '|' || coalesce(wait_event, '-')
           FROM pg_stat_activity WHERE application_name = 'refresh-cap' AND state <> 'idle'" >> "$base.waits"
    sleep 0.2
  done
  wait $pid; rc=$?
  t1=$(python3 -c 'import time;print(time.time())'); cpu1=$(pg_cpu_us); lsn1=$(psql_ "SELECT pg_current_wal_lsn()")
  wall=$(python3 -c "print(f'{$t1 - $t0:.1f}')")
  wal_mb=$(psql_ "SELECT round(pg_wal_lsn_diff('$lsn1', '$lsn0') / 1e6)")
  jvm=$(awk '/^user /{u=$2} /^sys /{s=$2} /^usage_usec /{c=$2/1e6} END{print (c > 0 ? c : u+s)}' "$base.work")
  result=$(grep -o 'RESULT work .*' "$base.work")
  changed=$(echo "$result" | grep -o 'cycle_changed_rows=[0-9]*' | grep -o '[0-9]*$')
  python3 - "$w" "$wall" "$cpu0" "$cpu1" "$jvm" "$changed" "$wal_mb" "$plan_ms" "$rc" "$cycle" <<'PY'
import sys
w, wall, c0, c1, jvm, changed, wal, plan_ms, rc, cycle = sys.argv[1:]
wall = float(wall); changed = int(changed or 0)
print(f"RUN workers={w} cycle={cycle} exit={rc} wall_s={wall:.1f} users_per_s={5_000_000 / wall:,.0f} "
      f"rows_changed={changed:,} rows_per_s={changed / wall:,.0f} pg_cores={(int(c1) - int(c0)) / 1e6 / wall:.2f} "
      f"jvm_cores={float(jvm) / wall:.2f} wal_mb={wal} plan_s={int(plan_ms) / 1000:.1f}")
PY
  n=$(wc -l < "$base.waits")
  echo "  sessions sampled: $n (every 200 ms); by state|wait type|event:"
  sort "$base.waits" | uniq -c | sort -rn | head -6 | awk -v n="$n" '{printf "    %5.1f%%  %s\n", 100*$1/n, $2}'
  echo "  $result" | cut -c1-400
done
echo "END $(date '+%Y-%m-%d %H:%M:%S %Z')"
