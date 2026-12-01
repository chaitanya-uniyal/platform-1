#!/usr/bin/env bash
# Read cutover drill (Initiative 2, Phase 6) on the local stack, with the SYNTHETIC 5,000,000-user seed.
#   infra/cutover/cutover_drill.sh <run-name>
# Steps:
#   0. discount-service on the host (profile local; its Flyway applies up to V12)
#   1. the database refuses the unsafe steps (reads under OLD_ONLY, a raise without a parity-scan)
#   2. DUAL_OLD_PRIMARY, shadow on at 0%: a load window (k6, Zipf users usr-*)
#   3. 1 -> 10 -> 50 -> 100%: parity-scan (must PASS, recorded), raise, load window; at 50% order events flow too
#   4. rollback under load: rollout_pct = 0, time until no read is served by ScyllaDB any more
#   5. parity-scan PASS, shadow off, back to OLD_ONLY
# Needs: postgres, redis, kafka, scylla healthy (Compose); the Phase 1 seed and Phase 3 backfill in place; jars built
# from the committed code (APP_JAR, TOOLKIT_JAR; default: the repo's target/); nothing on ports 8080, 9465.
# Output: infra/cutover/results/<run-name>/ (git-ignored); every RESULT line also in drill.txt.
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
RUN="$1"; OUT="$REPO/infra/cutover/results/$RUN"; mkdir -p "$OUT"
APP_JAR="${APP_JAR:-$REPO/discount-service/target/discount-service-0.1.0-SNAPSHOT.jar}"
TOOLKIT_JAR="${TOOLKIT_JAR:-$REPO/migration-toolkit/target/migration-toolkit-0.1.0-SNAPSHOT.jar}"
RATE="${RATE:-300}"; EVENTS="${EVENTS:-5000}"
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
URL=http://localhost:8080/actuator/prometheus
DC=(docker compose -f "$REPO/infra/docker-compose.yml" --profile load)

say() { echo "DRILL $(date '+%H:%M:%S') $*" | tee -a "$OUT/drill.txt"; }
psql() { docker exec infra-postgres-1 psql -U discount -d discount -v ON_ERROR_STOP=1 -tAc "$1"; }
reads() { psql "UPDATE feature_flags SET rollout_pct = $1, shadow = $2, updated_at = now() WHERE flag_key = 'new-store-reads'" > /dev/null; }
strategy() { psql "UPDATE migration_settings SET setting_value = '$1', updated_at = now() WHERE setting_key = 'entitlement-write-strategy'" > /dev/null; }
refused() {   # refused <what> <sql>: the statement must FAIL; its error is the evidence
  local err; if err=$(psql "$2" 2>&1); then say "UNEXPECTED: '$1' was accepted"; exit 1; fi
  say "REFUSED $1: $(echo "$err" | grep -o 'ERROR:.*' | head -1)"
}
scan() {   # a full parity-scan; it records its verdict in parity_scan_runs (the gate's evidence)
  local rc=0; "$JAVA_HOME/bin/java" -jar "$TOOLKIT_JAR" parity-scan --spring.profiles.active=local \
    --parity.rows-per-second=1000000 --toolkit.metrics.port=9465 > "$OUT/scan-$1.log" 2>&1 || rc=$?
  say "$(grep -o 'RESULT parity-scan.*' "$OUT/scan-$1.log") exit=$rc"
  say "recorded: $(psql "SELECT run_id || ' ' || verdict || ' finished ' || finished_at FROM parity_scan_runs ORDER BY run_id DESC LIMIT 1")"
  return $rc
}
load() {   # load <name>: k6 open model at RATE for 10 s warm-up + 60 s, users usr-0000001..usr-5000000 by Zipf s = 1.0
  local rc=0
  "${DC[@]}" run --rm --no-deps -e MODE=steady -e "RATE=$RATE" -e WARMUP=10s -e DURATION=60s -e USERS=5000000 \
    -e ZIPF_S=1.0 -e USER_PREFIX=usr- -e USER_PAD=7 -e BASE_URL=http://host.docker.internal:8080 -e "RUN=cutover-$RUN-$1" \
    k6 run --quiet /scripts/evaluate.js > "$OUT/k6-$1.txt" 2>&1 || rc=$?
  [[ $rc == 0 || $rc == 99 ]] || { say "k6 failed (exit $rc, see $OUT/k6-$1.txt)"; exit 1; }   # 99: an SLO threshold missed
}
window() {   # window <name> [background command]: snapshot, load (and the command alongside), snapshot, one RESULT line
  python3 "$REPO/infra/cutover/metrics.py" snap "$URL" "$OUT/m-$1-before.txt"
  load "$1"
  python3 "$REPO/infra/cutover/metrics.py" snap "$URL" "$OUT/m-$1-after.txt"
  say "$1 $(python3 "$REPO/infra/cutover/metrics.py" window "$OUT/m-$1-before.txt" "$OUT/m-$1-after.txt")"
  say "$1 k6 $(grep -o 'RESULT .*' "$OUT/k6-$1.txt" | paste -sd'|' -)"
}
produce() {   # EVENTS synthetic order events for the hottest users, versions above anything seeded or drilled before
  python3 - "$RUN" "$EVENTS" > "$OUT/events.txt" <<'PY'
import json, sys
run, n = sys.argv[1], int(sys.argv[2])
for i in range(n):
    user = f"usr-{1 + i:07d}"
    e = {"eventId": f"cutover-{run}-{i}", "userId": user, "orderId": f"o-cutover-{run}-{i}", "status": "PLACED",
         "countableOrderCount": 1 + i % 12, "version": 70_000_000 + i, "occurredAt": "2026-12-01T12:00:00Z"}
    print(f"{user}\t{json.dumps(e)}")
PY
  docker exec -i infra-kafka-1 /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 \
    --topic orders.placed --property parse.key=true --property "key.separator=$(printf '\t')" < "$OUT/events.txt"
}

say "code $(git -C "$REPO" rev-parse --short HEAD) harness_dirty=$(git -C "$REPO" status --porcelain -- discount-service migration-core migration-toolkit infra | wc -l | tr -d ' ') rate=$RATE/s events=$EVENTS"
say "host $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) cores, $(( $(sysctl -n hw.memsize) / 1073741824 )) GB; Docker $(docker version --format '{{.Server.Version}}')"

# 0. The app first: its Flyway brings the database to V12 (parity_scan_runs, the flag, the guards).
"$JAVA_HOME/bin/java" -jar "$APP_JAR" --spring.profiles.active=local > "$OUT/app.log" 2>&1 &
APP=$!; trap 'kill $APP 2>/dev/null || true' EXIT
T=0; until curl -sf localhost:8080/actuator/health/readiness > /dev/null; do
  sleep 1; T=$((T+1)); kill -0 $APP 2>/dev/null && [ $T -lt 180 ] || { say "discount-service did not become ready (see $OUT/app.log)"; exit 1; }
done
say "discount-service ready after ${T}s; flyway $(psql "SELECT max(version::int) FROM flyway_schema_history WHERE success"); strategy $(psql "SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy'"); new-store-reads $(psql "SELECT rollout_pct || '% shadow=' || shadow FROM feature_flags WHERE flag_key = 'new-store-reads'")"

# 1. What the database refuses.
refused "reads on ScyllaDB under OLD_ONLY" "UPDATE feature_flags SET rollout_pct = 10 WHERE flag_key = 'new-store-reads'"
strategy DUAL_OLD_PRIMARY
refused "a raise before any parity-scan finished" "UPDATE feature_flags SET rollout_pct = 10 WHERE flag_key = 'new-store-reads'"

# 2. Shadow at 0%: everyone served by PostgreSQL, every miss compared with ScyllaDB.
reads 0 true; sleep 7
window shadow-0

# 3. The ramp.
for pct in 1 10 50 100; do
  scan "before-$pct" || { say "parity-scan did not PASS: the ramp stops at $pct%"; exit 1; }
  reads $pct true; sleep 7
  say "new-store-reads -> $pct% (the instance follows within about 5 s)"
  if [[ $pct == 10 ]]; then
    refused "NEW_ONLY while 10% of reads are on ScyllaDB" "UPDATE migration_settings SET setting_value = 'NEW_ONLY' WHERE setting_key = 'entitlement-write-strategy'"
  fi
  if [[ $pct == 50 ]]; then
    before=$(psql "SELECT count(*) FROM processed_events WHERE event_id LIKE 'cutover-$RUN-%'")
    produce &
    PRODUCER=$!
    window "at-$pct"
    wait $PRODUCER
    t=0; until [ "$(psql "SELECT count(*) FROM processed_events WHERE event_id LIKE 'cutover-$RUN-%'")" -ge "$EVENTS" ] || [ $t -ge 300 ]; do sleep 1; t=$((t+1)); done
    say "events: $EVENTS produced, $(psql "SELECT count(*) FROM processed_events WHERE event_id LIKE 'cutover-$RUN-%'") applied (before: $before); outbox pending $(psql "SELECT count(*) FROM entitlement_outbox")"
  else
    window "at-$pct"
  fi
done
refused "OLD_ONLY while every read is on ScyllaDB" "UPDATE migration_settings SET setting_value = 'OLD_ONLY' WHERE setting_key = 'entitlement-write-strategy'"

# 4. Rollback under load: from the UPDATE to the last read ScyllaDB served.
python3 "$REPO/infra/cutover/metrics.py" snap "$URL" "$OUT/m-rollback-before.txt"
load rollback &
LOADER=$!
sleep 30
scylla_reads() { python3 "$REPO/infra/cutover/metrics.py" value "$URL" entitlement_store_read_seconds_count store=scylla; }
start=$(python3 -c 'import time; print(time.time())'); last_change=$start; prev=$(scylla_reads)
reads 0 true
say "rollback: new-store-reads -> 0% (scylla reads served so far: $prev)"
while :; do
  sleep 0.5; now=$(python3 -c 'import time; print(time.time())'); cur=$(scylla_reads)
  [[ $cur != "$prev" ]] && { last_change=$now; prev=$cur; }
  python3 -c "import sys; sys.exit(0 if $now - $last_change >= 10 or $now - $start >= 60 else 1)" && break
done
say "rollback: last ScyllaDB-served read $(python3 -c "print(f'{$last_change - $start:.1f}')") s after the UPDATE (polled every 0.5 s; quiet for 10 s after)"
wait $LOADER
python3 "$REPO/infra/cutover/metrics.py" snap "$URL" "$OUT/m-rollback-after.txt"
say "rollback $(python3 "$REPO/infra/cutover/metrics.py" window "$OUT/m-rollback-before.txt" "$OUT/m-rollback-after.txt")"
say "rollback k6 $(grep -o 'RESULT .*' "$OUT/k6-rollback.txt" | paste -sd'|' -)"

# 5. Back to the state before the drill, stores still equal.
scan after || say "final parity-scan did not PASS"
reads 0 false
strategy OLD_ONLY
say "done: strategy $(psql "SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy'"); new-store-reads $(psql "SELECT rollout_pct || '% shadow=' || shadow FROM feature_flags WHERE flag_key = 'new-store-reads'"); scans recorded $(psql "SELECT count(*) || ' (' || string_agg(verdict, ',' ORDER BY run_id) || ')' FROM parity_scan_runs")"
