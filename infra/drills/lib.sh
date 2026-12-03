# Initiative 2, Phase 8: helpers shared by the failure drills (sourced, not run). Bash 3.2 (macOS) compatible.
#
# Every drill:
#   - runs the COMMITTED code: APP_IMAGE and TOOLKIT_JAR from `eval "$(infra/drills/build.sh <dir>)"`;
#   - runs discount-service in its Compose container and sends k6 to it on the Compose network (http://app:8080), never
#     through Docker Desktop's host port proxy (I2 Phase 7: 57 `dial: i/o timeout` with the app on the host);
#   - runs toolkit commands in a container of their own (pinned, killable like a real process), except parity-sample,
#     which runs on the host so Prometheus scrapes it at host.docker.internal:9464;
#   - writes everything to infra/drills/results/<drill>/<run>/ (git-ignored) and its RESULT lines to drill.txt.
# shellcheck shell=bash

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
: "${APP_IMAGE:?run eval \"\$(infra/drills/build.sh <dir>)\" first}"
: "${TOOLKIT_JAR:?run eval \"\$(infra/drills/build.sh <dir>)\" first}"
export APP_IMAGE
DC=(docker compose -f "$REPO/infra/docker-compose.yml" --profile load --profile scylla --profile faults)
APP_METRICS=http://localhost:8080/actuator/prometheus

drill_init() {   # drill_init <drill> <run>: sets OUT, writes the header
  OUT="$REPO/infra/drills/results/$1/$2"
  mkdir -p "$OUT"
  : > "$OUT/drill.txt"
  local image_sha dirty
  image_sha=$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$APP_IMAGE")
  # A dev copy of the tree (no .git) reports code=dev-copy: only runs of the committed worktree are recorded.
  dirty=$(git -C "$REPO" status --porcelain -- discount-service migration-core migration-toolkit infra 2>/dev/null | wc -l | tr -d ' ' || true)
  say "drill $1 run $2: code $(git -C "$REPO" rev-parse --short HEAD 2>/dev/null || echo dev-copy) image $APP_IMAGE (revision $image_sha) harness_dirty=$dirty"
  say "host $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) cores, $(( $(sysctl -n hw.memsize) / 1073741824 )) GB; Docker $(docker version --format '{{.Server.Version}}'); $(pmset -g batt | head -1 | sed "s/.*'\(.*\)'.*/\1/")"
}

say() { echo "DRILL $(date '+%H:%M:%S') $*" | tee -a "$OUT/drill.txt"; }
fail() { say "FAILED: $*"; exit 1; }
now() { python3 -c 'import time; print(f"{time.time():.3f}")'; }
since() { python3 -c "print(f'{$(now) - $1:.1f}')"; }

psql() { docker exec infra-postgres-1 psql -U discount -d discount -v ON_ERROR_STOP=1 -tAc "$1"; }
cql() { docker exec infra-scylla-1 cqlsh -e "$1"; }
cql_value() { cql "$1" | sed -n 4p | tr -d ' '; }   # the first cell of a one-row result

strategy() { psql "UPDATE migration_settings SET setting_value = '$1', updated_at = now() WHERE setting_key = 'entitlement-write-strategy'" > /dev/null; }
reads() { psql "UPDATE feature_flags SET rollout_pct = $1, shadow = $2, updated_at = now() WHERE flag_key = 'new-store-reads'" > /dev/null; }
switches() {
  echo "strategy=$(psql "SELECT setting_value FROM migration_settings WHERE setting_key = 'entitlement-write-strategy'")" \
       "new-store-reads=$(psql "SELECT rollout_pct || '%/shadow=' || shadow FROM feature_flags WHERE flag_key = 'new-store-reads'")" \
       "cache-writes=$(psql "SELECT setting_value FROM migration_settings WHERE setting_key = 'cache-writes'")"
}
# A version base above every version stored: events of a re-run must not be stale (run-1 of drill 2 reused dev-1's).
next_version() { psql "SELECT max(version) + 1 FROM entitlements"; }

# After a FAILED drill: back to the baseline switches so the next drill can start (the evidence stays in the logs).
# Reads first (the guards refuse OLD_ONLY while reads are above 0), then the strategy through DUAL_OLD_PRIMARY.
restore_baseline() {
  reads 0 false || true
  strategy DUAL_OLD_PRIMARY || true
  strategy OLD_ONLY || true
  "${DC[@]}" stop app toxiproxy > /dev/null 2>&1 || true
  say "restored the baseline after a failure: $(switches)"
}

# The state every drill starts from and returns to (the Phase 7 end state).
require_baseline() {
  local s; s=$(switches)
  [[ "$s" == "strategy=OLD_ONLY new-store-reads=0%/shadow=false cache-writes=REDIS_ONLY" ]] || fail "not at the baseline: $s"
}

app_up() {   # app_up [scylla-address]: a fresh app container on APP_IMAGE, ScyllaDB at the address (default scylla:9042)
  APP_SCYLLA="${1:-scylla:9042}" "${DC[@]}" up -d --no-deps --force-recreate --wait app > "$OUT/compose-app.log" 2>&1 \
    || fail "the app did not become ready (docker logs infra-app-1)"
  say "app ready: $(docker inspect -f '{{.Config.Image}}' infra-app-1), ScyllaDB at ${1:-scylla:9042}"
}
app_down() { docker logs infra-app-1 > "$OUT/app.log" 2>&1 || true; "${DC[@]}" stop app > /dev/null 2>&1 || true; }

snap() { python3 "$REPO/infra/cutover/metrics.py" snap "$APP_METRICS" "$OUT/m-$1.txt"; }
metric() { python3 "$REPO/infra/cutover/metrics.py" value "$APP_METRICS" "$@"; }

# k6 against the app container: open model, Zipf s = 1.0 over the 5,000,000 SYNTHETIC usr-* users. Client-side
# numbers in k6-<name>.txt (RESULT lines), and in Prometheus under testid=drill-<name>. Rate: K6_RATE (default 500/s).
load() {   # load <name> <duration> [warmup]
  local rc=0
  "${DC[@]}" run --rm --no-deps -e MODE=steady -e "RATE=${K6_RATE:-500}" -e "WARMUP=${3:-10s}" -e "DURATION=$2" \
    -e USERS=5000000 -e ZIPF_S=1.0 -e USER_PREFIX=usr- -e USER_PAD=7 -e BASE_URL=http://app:8080 -e "RUN=drill-$1" \
    k6 run --quiet -o experimental-prometheus-rw --tag testid="drill-$1" /scripts/evaluate.js > "$OUT/k6-$1.txt" 2>&1 || rc=$?
  [[ $rc == 0 || $rc == 99 ]] || fail "k6 failed (exit $rc, see $OUT/k6-$1.txt)"   # 99: an SLO threshold missed
}
k6_result() { grep -o 'RESULT .*' "$OUT/k6-$1.txt" | paste -sd'|' -; }

# Toolkit commands in a container: pinned to cores 7-9, 1 GB, on the Compose network. TOOLKIT_MOUNT=<host>:<container>
# adds a bind mount (drill 5: the decommission snapshots, which must outlive the container).
toolkit_start() {   # toolkit_start <container-name> <args...>   (detached)
  local name="$1"; shift
  docker rm -f "$name" > /dev/null 2>&1 || true
  docker run -d --name "$name" --network infra_default --cpuset-cpus 7-9 --memory 1g ${TOOLKIT_MOUNT:+-v "$TOOLKIT_MOUNT"} \
    -e DB_URL=jdbc:postgresql://postgres:5432/discount -e DB_USER=discount -e DB_PASSWORD=discount \
    -e SCYLLA_CONTACT_POINTS=scylla:9042 -v "$TOOLKIT_JAR":/app.jar:ro eclipse-temurin:21.0.8_9-jre-noble \
    java -Xmx512m -XX:ActiveProcessorCount=3 -jar /app.jar "$@" > /dev/null
}
toolkit_finish() {   # toolkit_finish <container-name>: waits, keeps the log, prints its RESULT line, returns its exit code
  local rc
  rc=$(docker wait "$1")
  docker logs "$1" > "$OUT/$1.log" 2>&1
  docker rm "$1" > /dev/null
  say "$1 exit=$rc $(grep -o 'RESULT.*' "$OUT/$1.log" | tail -1)"
  return "$rc"
}
toolkit() { toolkit_start "$@"; toolkit_finish "$1"; }   # toolkit <name> <args...>: run to the end

# A full parity-scan (records its verdict in parity_scan_runs). The users it reported go to <name>-found.txt as
# "<user> <class>", sorted (the scan logs at most 10 examples per class: exact lists only for small injections).
scan() {   # scan <name> : returns the scan's exit code (0 = PASS)
  local rc=0
  toolkit "$1" parity-scan --parity.rows-per-second=1000000 || rc=$?
  { grep 'parity mismatch' "$OUT/$1.log" || true; } | sed -E 's/.*parity mismatch ([a-z_]+) .*user=([^ ]+) .*/\2 \1/' \
    | sort -u > "$OUT/$1-found.txt"
  return $rc
}

pg_cpu() { docker stats --no-stream --format '{{.CPUPerc}}' infra-postgres-1; }
promq() {   # promq <expr>: the instant vector as "label=value ..." (python3 on macOS is 3.9)
  curl -s --data-urlencode "query=$1" 127.0.0.1:9090/api/v1/query | python3 -c '
import json, sys
r = json.load(sys.stdin)["data"]["result"]
print(" ".join("%s=%.6g" % (",".join(v for k, v in sorted(x["metric"].items()) if k != "__name__") or "value", float(x["value"][1])) for x in r) or "none")'
}

# SYNTHETIC order events on orders.placed: <n> events, one per user usr-<first>..usr-<first+n-1>, version <base>+i, so
# every event is newer than anything seeded or drilled before (keep <base> above the versions in docs/HANDOFF.md).
produce() {   # produce <batch> <first-user-number> <n> <version-base>
  # Event IDs are drill8-<run>-<batch>-<i>: a re-run under the same name would send duplicates (deduped, nothing
  # written: drill 2's second run-1). Refuse instead.
  [[ "$(processed "$1")" == 0 ]] || fail "events drill8-$RUN-$1-* were already processed: use a new run name"
  python3 - "$RUN-$1" "$2" "$3" "$4" > "$OUT/events-$1.txt" <<'PY'
import json, sys
batch, first, n, base = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
for i in range(n):
    user = f"usr-{first + i:07d}"
    e = {"eventId": f"drill8-{batch}-{i}", "userId": user, "orderId": f"o-drill8-{batch}-{i}", "status": "PLACED",
         "countableOrderCount": 1 + i % 12, "version": base + i, "occurredAt": "2026-12-02T12:00:00Z"}
    print(f"{user}\t{json.dumps(e)}")
PY
  docker exec -i infra-kafka-1 /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 \
    --topic orders.placed --property parse.key=true --property "key.separator=$(printf '\t')" < "$OUT/events-$1.txt"
}
processed() { psql "SELECT count(*) FROM processed_events WHERE event_id LIKE 'drill8-$RUN-$1-%'"; }
wait_processed() {   # wait_processed <batch> <n> [timeout-s]: prints the seconds it took
  local t0; t0=$(now)
  until [[ "$(processed "$1")" -ge "$2" ]]; do
    sleep 1; python3 -c "import sys; sys.exit(0 if $(now) - $t0 < ${3:-300} else 1)" || { echo "timeout"; return; }
  done
  since "$t0"
}
outbox() { psql "SELECT count(*) FROM entitlement_outbox"; }

# Toxiproxy (Compose profile faults): one proxy, "scylla", listening on toxiproxy:9142 for the app.
TOXI=http://127.0.0.1:8474
faults_up() {
  "${DC[@]}" up -d --wait toxiproxy > /dev/null 2>&1 || fail "toxiproxy did not start"
  curl -s -X DELETE "$TOXI/proxies/scylla" > /dev/null || true
  curl -sf -X POST "$TOXI/proxies" -d '{"name":"scylla","listen":"0.0.0.0:9142","upstream":"scylla:9042","enabled":true}' > /dev/null \
    || fail "could not create the toxiproxy proxy"
  say "fault proxy ready: toxiproxy:9142 -> scylla:9042"
}
link() {   # link up|down: down closes the app's connections to ScyllaDB and refuses new ones
  local on; on=$([[ $1 == up ]] && echo true || echo false)
  curl -sf -X POST "$TOXI/proxies/scylla" -d "{\"enabled\":$on}" > /dev/null || fail "toxiproxy: link $1 failed"
}
toxic_add() {   # toxic_add <name> <type> <stream> <attributes-json>
  curl -sf -X POST "$TOXI/proxies/scylla/toxics" \
    -d "{\"name\":\"$1\",\"type\":\"$2\",\"stream\":\"$3\",\"attributes\":$4}" > /dev/null || fail "toxiproxy: toxic $1 failed"
}
toxic_rm() { curl -sf -X DELETE "$TOXI/proxies/scylla/toxics/$1" > /dev/null || fail "toxiproxy: removing $1 failed"; }
faults_down() { curl -s -X DELETE "$TOXI/proxies/scylla" > /dev/null || true; "${DC[@]}" stop toxiproxy > /dev/null 2>&1 || true; }

# parity-sample on the host (Prometheus scrapes host.docker.internal:9464), for the drill's duration.
sampler_start() {   # sampler_start <seconds>
  "$JAVA_HOME/bin/java" -jar "$TOOLKIT_JAR" parity-sample --spring.profiles.active=local --parity.sample.duration="$1s" \
    > "$OUT/sample.log" 2>&1 &
  SAMPLER=$!
  local t=0; until curl -sf 127.0.0.1:9464/metrics > /dev/null; do sleep 1; t=$((t+1)); [[ $t -lt 60 ]] || fail "parity-sample did not start"; done
  say "parity-sample running (pid $SAMPLER) for at most $1 s"
}
sampler_stop() {
  [[ -n "${SAMPLER:-}" ]] || return 0
  kill -TERM "$SAMPLER" 2>/dev/null || true; wait "$SAMPLER" 2>/dev/null || true; SAMPLER=
  say "$(grep -o 'RESULT parity-sample.*' "$OUT/sample.log" | tail -1)"
}
sampler_metric() { curl -sf 127.0.0.1:9464/metrics | awk -v m="$1" '$1 ~ "^"m"({|$)" {s+=$2} END {printf "%d", s}'; }
