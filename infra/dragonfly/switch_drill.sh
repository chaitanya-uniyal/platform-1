#!/usr/bin/env bash
# Initiative 2, Phase 7: the staged cache switch from Redis to Dragonfly, and its rollback, on the local stack under
# load (SYNTHETIC: the 5,000,000 usr-* users of the I2 seed, Zipf s = 1.0).
#   infra/dragonfly/switch_drill.sh <run-name>
# Steps:
#   0. both caches emptied (they hold only copies); discount-service on the host (profile local; Flyway up to V13)
#   1. REDIS_ONLY: a load window warms Redis
#   2. Dragonfly REPLICAOF redis: sync, then every key compared (quiet)
#   3. cache-writes BOTH ('replica' stated), then REPLICAOF NO ONE: the service writes both; compared again
#   4. reads 1 -> 10 -> 50 -> 100% on Dragonfly, a load window each; at 50% order events flow (evictions on both)
#   5. rollback under load: reads 0%; time to the last Dragonfly read; Redis's miss ratio after (warm?)
#   6. back to 100%, then DRAGONFLY_ONLY (Redis no longer written), one window
#   7. back to the start: Redis flushed, BOTH ('flushed' stated), reads 0, REDIS_ONLY; caches emptied
# Needs: postgres, redis, dragonfly (--profile dragonfly), kafka healthy; APP_JAR built from the committed code;
# nothing on port 8080. Output: infra/dragonfly/results/<run-name>/ (git-ignored).
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
RUN="$1"; OUT="$REPO/infra/dragonfly/results/$RUN"; mkdir -p "$OUT"
APP_JAR="${APP_JAR:-$REPO/discount-service/target/discount-service-0.1.0-SNAPSHOT.jar}"
RATE="${RATE:-300}"; EVENTS="${EVENTS:-5000}"
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
URL=http://localhost:8080/actuator/prometheus
M=(python3 "$REPO/infra/cutover/metrics.py"); KV=(python3 "$REPO/infra/dragonfly/kv.py")
DC=(docker compose -f "$REPO/infra/docker-compose.yml" --profile load)

say() { echo "DRILL $(date '+%H:%M:%S') $*" | tee -a "$OUT/drill.txt"; }
psql() { docker exec -i infra-postgres-1 psql -U discount -d discount -v ON_ERROR_STOP=1 -tAq "$@"; }
r() { docker exec infra-redis-1 redis-cli "$@"; }
d() { docker exec infra-dragonfly-1 redis-cli "$@"; }
writes() { psql -c "UPDATE migration_settings SET setting_value = '$1', updated_at = now() WHERE setting_key = 'cache-writes'"; }
enter_both() {   # $1 = replica | flushed: the statement V13 asks for, in the same transaction
  psql <<SQL
BEGIN;
SET LOCAL cache.target_fresh = '$1';
SET LOCAL audit.reason = 'I2 Phase 7 drill $RUN: target tier $1';
UPDATE migration_settings SET setting_value = 'BOTH', updated_at = now() WHERE setting_key = 'cache-writes';
COMMIT;
SQL
}
reads() { psql -c "UPDATE feature_flags SET rollout_pct = $1, updated_at = now() WHERE flag_key = 'cache-dragonfly-reads'"; }
state() { psql -c "SELECT (SELECT setting_value FROM migration_settings WHERE setting_key = 'cache-writes') || ' reads ' || (SELECT rollout_pct FROM feature_flags WHERE flag_key = 'cache-dragonfly-reads') || '%'"; }
load() {   # load <name>: k6 open model at RATE for 10 s warm-up + 60 s
  local rc=0
  "${DC[@]}" run --rm --no-deps -e MODE=steady -e "RATE=$RATE" -e WARMUP=10s -e DURATION=60s -e USERS=5000000 \
    -e ZIPF_S=1.0 -e USER_PREFIX=usr- -e USER_PAD=7 -e BASE_URL=http://host.docker.internal:8080 -e "RUN=dragonfly-$RUN-$1" \
    k6 run --quiet /scripts/evaluate.js > "$OUT/k6-$1.txt" 2>&1 || rc=$?
  [[ $rc == 0 || $rc == 99 ]] || { say "k6 failed (exit $rc, see $OUT/k6-$1.txt)"; exit 1; }
}
window() {   # window <name>: snapshot, load, snapshot, one RESULT line for the cache and one for k6
  "${M[@]}" snap "$URL" "$OUT/m-$1-before.txt"; load "$1"; "${M[@]}" snap "$URL" "$OUT/m-$1-after.txt"
  say "$1 [$(state)] $("${M[@]}" cache-window "$OUT/m-$1-before.txt" "$OUT/m-$1-after.txt")"
  say "$1 k6 $(grep -o 'RESULT .*' "$OUT/k6-$1.txt" | paste -sd'|' -)"
}
compare() { say "$1 $("${KV[@]}" compare 127.0.0.1:6379 127.0.0.1:6380 'ent:*')"; }
produce() {   # EVENTS order events for the hottest users, versions above every earlier drill (70,000,000+ in Phase 6)
  python3 - "$RUN" "$EVENTS" > "$OUT/events.txt" <<'PY'
import json, sys
run, n = sys.argv[1], int(sys.argv[2])
for i in range(n):
    user = f"usr-{1 + i:07d}"
    e = {"eventId": f"dragonfly-{run}-{i}", "userId": user, "orderId": f"o-dragonfly-{run}-{i}", "status": "PLACED",
         "countableOrderCount": 1 + (i + 5) % 12, "version": 80_000_000 + i, "occurredAt": "2026-12-02T12:00:00Z"}
    print(f"{user}\t{json.dumps(e)}")
PY
  docker exec -i infra-kafka-1 /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 \
    --topic orders.placed --property parse.key=true --property "key.separator=$(printf '\t')" < "$OUT/events.txt"
}

say "code $(git -C "$REPO" rev-parse --short HEAD) harness_dirty=$(git -C "$REPO" status --porcelain -- discount-service infra | wc -l | tr -d ' ') rate=$RATE/s events=$EVENTS"
say "host $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) cores; redis $(r INFO server | tr -d '\r' | grep '^redis_version'); dragonfly $(d INFO server | tr -d '\r' | grep '^dragonfly_version')"

# 0. Known state: both caches empty, Dragonfly a master, then the app (its Flyway brings the database to V13).
d REPLICAOF NO ONE > /dev/null; r FLUSHALL > /dev/null; d FLUSHALL > /dev/null
"$JAVA_HOME/bin/java" -jar "$APP_JAR" --spring.profiles.active=local > "$OUT/app.log" 2>&1 &
APP=$!; trap 'kill $APP 2>/dev/null || true' EXIT
T=0; until curl -sf localhost:8080/actuator/health/readiness > /dev/null; do
  sleep 1; T=$((T+1)); kill -0 $APP 2>/dev/null && [ $T -lt 180 ] || { say "discount-service did not become ready (see $OUT/app.log)"; exit 1; }
done
say "discount-service ready after ${T}s; flyway $(psql -c "SELECT max(version::int) FROM flyway_schema_history WHERE success"); $(state)"

# 1. Redis warms with real traffic.
window redis-only

# 2. Dragonfly warms by replication; every key compared on a quiet master.
say "REPLICAOF redis 6379: $(d REPLICAOF redis 6379)"
say "$("${KV[@]}" wait-sync 127.0.0.1:6380 600)"
compare replica

# 3. The service starts writing Dragonfly (BOTH), then Dragonfly stops replicating. Until the promotion its writes are
#    refused (READONLY, counted as tier errors) and replication delivers the same data.
enter_both replica; sleep 7
say "cache-writes BOTH ($(state)); REPLICAOF NO ONE: $(d REPLICAOF NO ONE)"
compare promoted

# 4. The ramp.
for pct in 1 10 50 100; do
  reads $pct; sleep 7
  if [[ $pct == 50 ]]; then
    produce & PRODUCER=$!
    window "reads-$pct"
    wait $PRODUCER
    t=0; until [ "$(psql -c "SELECT count(*) FROM processed_events WHERE event_id LIKE 'dragonfly-$RUN-%'")" -ge "$EVENTS" ] || [ $t -ge 300 ]; do sleep 1; t=$((t+1)); done
    say "events: $EVENTS produced, $(psql -c "SELECT count(*) FROM processed_events WHERE event_id LIKE 'dragonfly-$RUN-%'") applied"
    compare after-events
  else
    window "reads-$pct"
  fi
done

# 5. Rollback under load: from the UPDATE to the last lookup Dragonfly served.
"${M[@]}" snap "$URL" "$OUT/m-rollback-before.txt"
load rollback & LOADER=$!
sleep 30
df_lookups() { "${M[@]}" value "$URL" entitlement_cache_tier_lookups_total tier=dragonfly; }
"${M[@]}" snap "$URL" "$OUT/m-rollback-at.txt"
start=$(python3 -c 'import time; print(time.time())'); last_change=$start; prev=$(df_lookups)
reads 0
say "rollback: cache-dragonfly-reads -> 0%"
while :; do
  sleep 0.5; now=$(python3 -c 'import time; print(time.time())'); cur=$(df_lookups)
  [[ $cur != "$prev" ]] && { last_change=$now; prev=$cur; }
  python3 -c "import sys; sys.exit(0 if $now - $last_change >= 10 or $now - $start >= 60 else 1)" && break
done
say "rollback: last Dragonfly lookup $(python3 -c "print(f'{$last_change - $start:.1f}')") s after the UPDATE (polled every 0.5 s; quiet for 10 s after)"
wait $LOADER
"${M[@]}" snap "$URL" "$OUT/m-rollback-after.txt"
say "rollback before-the-UPDATE $("${M[@]}" cache-window "$OUT/m-rollback-before.txt" "$OUT/m-rollback-at.txt")"
say "rollback after-the-UPDATE $("${M[@]}" cache-window "$OUT/m-rollback-at.txt" "$OUT/m-rollback-after.txt")"
say "rollback k6 $(grep -o 'RESULT .*' "$OUT/k6-rollback.txt" | paste -sd'|' -)"

# 6. Forward again, then the decommission step: Redis no longer written.
reads 100; sleep 7
writes DRAGONFLY_ONLY; sleep 7
redis_keys_before=$(r DBSIZE)
window dragonfly-only
say "under DRAGONFLY_ONLY: redis keys $redis_keys_before -> $(r DBSIZE) (expires only), dragonfly keys $(d DBSIZE)"

# 7. Back to the start state, the way the guards demand: Redis emptied before it is written again ('flushed').
r FLUSHALL > /dev/null
enter_both flushed; reads 0; writes REDIS_ONLY
r FLUSHALL > /dev/null; d FLUSHALL > /dev/null
say "done: $(state); both caches emptied; dragonfly role $(d ROLE | head -1)"
