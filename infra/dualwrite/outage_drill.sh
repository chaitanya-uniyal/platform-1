#!/usr/bin/env bash
# Dual-write outage drill (Initiative 2, Phase 4) on the local stack: discount-service on the host (profile local) in
# DUAL_OLD_PRIMARY while order events flow; ScyllaDB is stopped mid-stream and started again.
#   infra/dualwrite/outage_drill.sh <run-name> [events-per-batch]
# Needs: postgres, redis, kafka and scylla (profile scylla) healthy; the Phase 1 seed and the Phase 3 backfill in place;
# `mvn -B -q package -DskipTests` built; nothing on ports 8080/8090. Leaves the strategy at OLD_ONLY afterwards.
# Output: infra/dualwrite/results/<run-name>/ (git-ignored).
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
RUN="$1"; N="${2:-5000}"; OUT="$REPO/infra/dualwrite/results/$RUN"; mkdir -p "$OUT"
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
COMPOSE=(docker compose -f "$REPO/infra/docker-compose.yml" --profile scylla)
say() { echo "DRILL $(date '+%H:%M:%S') $*" | tee -a "$OUT/drill.txt"; }
psql() { docker exec infra-postgres-1 psql -U discount -d discount -tAc "$1"; }
metric() { curl -s localhost:8080/actuator/prometheus | awk -v m="$1" '$1 ~ "^"m"({|$)" {s+=$2} END {print s+0}'; }
strategy() { psql "UPDATE migration_settings SET setting_value = '$1', updated_at = now() WHERE setting_key = 'entitlement-write-strategy'" > /dev/null; }
produce() {   # produce <batch> <first-user> : N events, one per user, versions far above anything seeded
  python3 - "$1" "$2" "$N" > "$OUT/events-$1.txt" <<'PY'
import json, sys
batch, first, n = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
for i in range(n):
    user = f"usr-{first + i:07d}"
    e = {"eventId": f"drill-{batch}-{i}", "userId": user, "orderId": f"o-{batch}-{i}", "status": "PLACED",
         "countableOrderCount": 1 + i % 12, "version": 50_000_000 + (0 if batch == "A" else 1_000_000) + i,
         "occurredAt": "2026-11-30T12:00:00Z"}
    print(f"{user}\t{json.dumps(e)}")
PY
  docker exec -i infra-kafka-1 /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 \
    --topic orders.placed --property parse.key=true --property "key.separator=$(printf '\t')" < "$OUT/events-$1.txt"
}
processed() { psql "SELECT count(*) FROM processed_events WHERE event_id LIKE 'drill-$1-%'"; }
wait_processed() { local t=0; until [ "$(processed "$1")" -ge "$N" ] || [ $t -ge 300 ]; do sleep 1; t=$((t+1)); done; echo "$t"; }

say "code $(git -C "$REPO" rev-parse --short HEAD) harness_dirty=$(git -C "$REPO" status --porcelain -- discount-service migration-core migration-toolkit infra | wc -l | tr -d ' ') events/batch=$N"
# The app first: its Flyway creates migration_settings and entitlement_outbox (V8) on a database that predates them.
"$JAVA_HOME/bin/java" -jar "$REPO/discount-service/target/discount-service-0.1.0-SNAPSHOT.jar" --spring.profiles.active=local \
  > "$OUT/app.log" 2>&1 &
APP=$!; trap 'kill $APP 2>/dev/null || true' EXIT
T=0; until curl -sf localhost:8080/actuator/health/readiness > /dev/null; do
  sleep 1; T=$((T+1)); kill -0 $APP 2>/dev/null && [ $T -lt 120 ] || { say "discount-service did not become ready (see $OUT/app.log)"; exit 1; }
done
psql "DELETE FROM processed_events WHERE event_id LIKE 'drill-%'; DELETE FROM entitlement_outbox" > /dev/null
strategy DUAL_OLD_PRIMARY; sleep 6   # every instance follows within dual-write.strategy-refresh-after (5 s)
say "discount-service ready (pid $APP), strategy DUAL_OLD_PRIMARY, gauge=$(metric 'entitlement_write_strategy{strategy=\"DUAL_OLD_PRIMARY\"')"

produce A 1; say "batch A ($N events) processed in $(wait_processed A) s with ScyllaDB up; outbox pending=$(psql 'SELECT count(*) FROM entitlement_outbox')"
"${COMPOSE[@]}" stop scylla > /dev/null 2>&1; say "ScyllaDB STOPPED"
produce B 100001; say "batch B ($N events) processed in $(wait_processed B) s with ScyllaDB down; outbox pending=$(psql 'SELECT count(*) FROM entitlement_outbox')"
say "metrics: outbox_pending=$(metric entitlement_outbox_pending) oldest_age_s=$(metric entitlement_outbox_oldest_age_seconds) applied=$(metric 'entitlement_events_total{result=\"applied\"') store_connected=$(metric entitlement_store_new_connected)"
say "dead-lettered drill events: $(grep -c 'drill-' "$OUT/app.log" | tr -d ' ') log lines mention drill events (expect 0)"
"${COMPOSE[@]}" up -d --wait scylla > /dev/null 2>&1; START=$(date +%s); say "ScyllaDB STARTED (healthy)"
until [ "$(psql 'SELECT count(*) FROM entitlement_outbox')" = 0 ] || [ $(( $(date +%s) - START )) -ge 300 ]; do sleep 1; done
say "outbox drained in $(( $(date +%s) - START )) s after ScyllaDB was healthy; pending=$(psql 'SELECT count(*) FROM entitlement_outbox')"
grep -E "outbox relay delivered|ScyllaDB connected again|cannot connect" "$OUT/app.log" | sed 's/.*\] //' | head -5 | tee -a "$OUT/drill.txt"
strategy OLD_ONLY; kill $APP; wait $APP 2>/dev/null || true; trap - EXIT; say "strategy back to OLD_ONLY, app stopped"

"$JAVA_HOME/bin/java" -jar "$REPO/migration-toolkit/target/migration-toolkit-0.1.0-SNAPSHOT.jar" reconcile \
  --spring.profiles.active=local --backfill.rows-per-second=1000000 > "$OUT/reconcile.log" 2>&1 && RC=0 || RC=$?
grep -o 'RESULT reconcile.*' "$OUT/reconcile.log" | tee -a "$OUT/drill.txt"; say "reconcile exit code $RC (0 = nothing different)"
