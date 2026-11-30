#!/usr/bin/env bash
# Backfill kill drills (Initiative 2, Phase 3) against the local stack: PostgreSQL (the source, cores 1-2) and ScyllaDB
# (profile scylla, cores 5-6). The toolkit runs in a container on cores 7-9 so it can be killed like a real process.
#   infra/backfill/kill_drill.sh <run-name>
# Needs: `mvn -B -q -pl migration-toolkit package -DskipTests`, both stores healthy. EMPTIES discount.entitlements in
# ScyllaDB first (the drill must start from nothing). Output: infra/backfill/results/<run-name>/ (git-ignored).
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
RUN="$1"; OUT="$REPO/infra/backfill/results/$RUN"; mkdir -p "$OUT"
JAR="$REPO/migration-toolkit/target/migration-toolkit-0.1.0-SNAPSHOT.jar"
JOB="drill-$RUN"
say() { echo "DRILL $(date '+%H:%M:%S') $*" | tee -a "$OUT/drill.txt"; }
cql() { docker exec infra-scylla-1 cqlsh -e "$1"; }
checkpoint() { cql "SELECT last_key, rows_copied, pages, status, owner FROM discount.backfill_checkpoint WHERE job_id = '$1';" | sed -n '4p'; }
scylla_rows() { cql "SELECT count(*) FROM discount.entitlements USING TIMEOUT 300s;" | sed -n '4p' | tr -d ' '; }
toolkit() {   # toolkit <container-name> <args...>   (detached; logs kept until removed)
  local name="$1"; shift
  docker run -d --name "$name" --network infra_default --cpuset-cpus 7-9 --memory 1g \
    -e DB_URL=jdbc:postgresql://postgres:5432/discount -e DB_USER=discount -e DB_PASSWORD=discount \
    -e SCYLLA_CONTACT_POINTS=scylla:9042 -v "$JAR":/app.jar:ro eclipse-temurin:21.0.8_9-jre-noble \
    java -Xmx512m -XX:ActiveProcessorCount=3 -jar /app.jar "$@" > /dev/null
}
finish() { docker wait "$1" > /dev/null; docker logs "$1" > "$OUT/$1.log" 2>&1; docker rm "$1" > /dev/null; grep -o 'RESULT.*' "$OUT/$1.log" | tee -a "$OUT/drill.txt" || true; }
pg_cpu() { docker stats --no-stream --format '{{.CPUPerc}}' infra-postgres-1; }

say "code $(git -C "$REPO" rev-parse --short HEAD) harness_dirty=$(git -C "$REPO" status --porcelain -- migration-toolkit infra | wc -l | tr -d ' ')"
toolkit migrate scylla-migrate; finish migrate
cql "TRUNCATE discount.entitlements;"
for j in "$JOB" "$JOB-unlimited" "$JOB-limited"; do   # one at a time: a conditional (LWT) delete allows no IN
  cql "DELETE FROM discount.backfill_checkpoint WHERE job_id = '$j' IF EXISTS;" > /dev/null
done
say "source rows: $(docker exec infra-postgres-1 psql -U discount -d discount -tAc 'SELECT count(*) FROM entitlements')"

# 0. What the rate limit protects: 30 s unlimited vs 30 s at the default 20,000 rows/s (PostgreSQL CPU sampled at 15 s).
for mode in unlimited limited; do
  rate=$([ "$mode" = unlimited ] && echo 1000000000 || echo 20000)
  toolkit "bf-$mode" backfill --backfill.job-id="$JOB-$mode" --backfill.rows-per-second="$rate"
  sleep 15; say "$mode: postgres CPU at 15 s = $(pg_cpu) (200% = both cores)"; sleep 15
  docker stop -t 30 "bf-$mode" > /dev/null; finish "bf-$mode"
done
cql "TRUNCATE discount.entitlements;"

# 1. SIGKILL mid-run: no cleanup at all.
toolkit bf-kill backfill --backfill.job-id="$JOB"
sleep 30; docker kill -s KILL bf-kill > /dev/null; say "SIGKILL sent"; finish bf-kill
say "checkpoint after SIGKILL: $(checkpoint "$JOB")"
say "rows in ScyllaDB after SIGKILL: $(scylla_rows)"

# 2. Resume, then SIGTERM mid-run: finish the page, save the checkpoint, exit.
toolkit bf-term backfill --backfill.job-id="$JOB"
sleep 30; docker stop -t 30 bf-term > /dev/null; say "SIGTERM sent (docker stop)"; finish bf-term
grep -E "STOPPED|SIGTERM|resum|starting after" "$OUT/bf-term.log" | sed 's/.*\] //' | tee -a "$OUT/drill.txt"
say "checkpoint after SIGTERM: $(checkpoint "$JOB")"
say "rows in ScyllaDB after SIGTERM: $(scylla_rows)"

# 3. Resume to the end, then verify.
toolkit bf-done backfill --backfill.job-id="$JOB"; finish bf-done
grep -E "starting after" "$OUT/bf-done.log" | sed 's/.*\] //' | tee -a "$OUT/drill.txt"
say "checkpoint at the end: $(checkpoint "$JOB")"
toolkit verify backfill-verify; finish verify
