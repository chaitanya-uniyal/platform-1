#!/usr/bin/env bash
# Phase 8: one load run of the COMMITTED code, from a known state, with client (k6) and server (Prometheus) numbers
# and a validity verdict saved side by side. Works with macOS's bash 3.2.
#
#   infra/load/run.sh <run-name>            exit 0 = VALID, 3 = INVALID (see the RESULT lines), 2 = refused
#
# Load parameters (environment, passed to infra/k6/evaluate.js):
#   MODE (steady|ramp) RATE WARMUP DURATION STAGES USERS ZIPF_S VUS MAX_VUS SLO_P99_MS PREWARM_REQS PREWARM_VUS
# Run controls:
#   BUILD=0 APP_IMAGE=<tag>  measure an image built by an earlier run instead of building HEAD (for A/B interleaving)
#   APP_GC, APP_JAVA_OPTS    replace the collector / add JVM flags for this run (needs the default RESTART=1)
#   RESTART=0                keep the running app container (and its JIT state)
#   PREWARM=0                skip the fixed-count pre-warm
#   FREEZE_MS=<ms> [FREEZE_AT=<s>]  failure injection: `docker pause` the app for FREEZE_MS, FREEZE_AT seconds after
#                            the measured k6 run starts (default 90: 30 s into the window after a 60 s warm-up), and
#                            write <run>-freeze.txt (epoch s: before pause, after pause, after unpause). The run is
#                            then INVALID by design (dropped iterations); infra/load/freeze_recovery.py reads it.
#   FORCE=1 / ALLOW_DIRTY=1 / ALLOW_FOREIGN=1   override the Low Power Mode / uncommitted-code / foreign-container checks
#
# Steps: refuse unsafe conditions; build the jar and an image tagged with the commit; reset the switches, flush
# Redis, start a fresh JVM; pre-warm the cache with a fixed number of requests (same cache state at every RATE);
# run k6; read the server side for the measured window (infra/load/server_stats.py), including the CPU of every
# container from `docker stats`, and decide VALID or INVALID.
# Output in infra/k6/results/ (git-ignored): <run>.json, <run>-prewarm.json, <run>-server.json, <run>-docker-stats.txt,
# <run>-jvm.log if APP_JAVA_OPTS sent a JVM log to /tmp/jvm.log, <run>.jfr if it started a recording to /tmp/app.jfr.
set -euo pipefail
RUN=${1:?usage: run.sh <run-name>}
# A laptop that sleeps mid-run produces garbage numbers (it happened twice: Phase 7 on battery, Phase 8 on AC).
# caffeinate -i (no idle sleep) -s (no system sleep on AC) for the whole run.
if [[ -z "${CAFFEINATED:-}" ]]; then
  CAFFEINATED=1 exec caffeinate -is "$0" "$@"
fi
INFRA="$(cd "$(dirname "$0")/.." && pwd)"
REPO="$(cd "$INFRA/.." && pwd)"
cd "$INFRA"
# COMPOSE_PROJECT_NAME + COMPOSE_OVERRIDE (+ PROMETHEUS_URL for the analysis) run against a separate, disposable
# stack: infra/load/fresh_volume_check.sh uses that to test a fresh database volume without touching this one.
dc=(docker compose -f docker-compose.yml ${COMPOSE_OVERRIDE:+-f "$COMPOSE_OVERRIDE"} --profile load)
RESULTS=k6/results
mkdir -p "$RESULTS"
rm -f "$RESULTS/$RUN.json" "$RESULTS/$RUN-prewarm.json" "$RESULTS/$RUN-server.json" "$RESULTS/$RUN-docker-stats.txt" \
  "$RESULTS/$RUN-jvm.log" "$RESULTS/$RUN-freeze.txt" "$RESULTS/$RUN.jfr"

refuse() { echo "run.sh: refusing: $*" >&2; exit 2; }
trap 'exit 130' INT

# 1. Conditions that would make the numbers meaningless.
lpm=$(pmset -g | awk '/lowpowermode/ {print $2}')
power=$(pmset -g ps | head -1 | sed -E "s/.*'(.*)'.*/\1/")
battery=$(pmset -g batt | grep -Eo '[0-9]+%' | head -1)
[[ "$lpm" == 0 || "${FORCE:-0}" == 1 ]] \
  || refuse "macOS Low Power Mode is on (drawing from $power): the CPU is throttled. FORCE=1 to run anyway."
mine=$("${dc[@]}" ps -q | sort)
others=$(comm -13 <(echo "$mine") <(docker ps -q --no-trunc | sort) | tr '\n' ' ')
if [[ -n "${others// /}" && "${ALLOW_FOREIGN:-0}" != 1 ]]; then
  # shellcheck disable=SC2086  # $others is a list of IDs and must split into separate arguments
  refuse "containers outside this stack are running; they are not pinned and share the app's cores: $(docker inspect -f '{{.Name}}' $others | tr '\n' ' ')"
fi
[[ "${RESTART:-1}" == 1 || -z "${APP_JAVA_OPTS:-}${APP_GC:-}" ]] \
  || refuse "APP_JAVA_OPTS / APP_GC only apply to a new container; drop RESTART=0"
[[ -z "${FREEZE_MS:-}" || ( "$FREEZE_MS" =~ ^[0-9]+$ && "${FREEZE_AT:-90}" =~ ^[0-9]+$ ) ]] \
  || refuse "FREEZE_MS and FREEZE_AT must be whole numbers (milliseconds, seconds)"

# 2. The code being measured: HEAD, built now, in an image tagged with the commit.
# The harness (k6 scripts, SQL, analysis) is read live from infra/, so it must be committed whatever BUILD is; the
# first version checked only when building, and ab.sh always passes BUILD=0 (found in the Phase 8 review).
harness_sha=$(git -C "$REPO" rev-parse --short=12 HEAD)
harness_dirty=$(git -C "$REPO" status --porcelain -- infra | wc -l | tr -d ' ')
[[ "$harness_dirty" == 0 || "${ALLOW_DIRTY:-0}" == 1 ]] \
  || refuse "uncommitted changes under infra/ (the load model and analysis a result used must be committed). ALLOW_DIRTY=1 to override."
if [[ "${BUILD:-1}" == 1 ]]; then
  dirty=$(git -C "$REPO" status --porcelain -- discount-service infra | wc -l | tr -d ' ')
  [[ "$dirty" == 0 || "${ALLOW_DIRTY:-0}" == 1 ]] \
    || refuse "uncommitted changes under discount-service/ or infra/ (a result must name the code it measured). ALLOW_DIRTY=1 to override."
  sha=$(git -C "$REPO" rev-parse --short=12 HEAD)
  [[ "$dirty" == 0 ]] || sha="$sha-dirty"
  (cd "$REPO" && JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -B -q -pl discount-service -am package -DskipTests)
  APP_IMAGE="platform1/discount-service:$sha"
  docker build -q --build-arg GIT_SHA="$sha" -t "$APP_IMAGE" "$REPO/discount-service" > /dev/null
fi
: "${APP_IMAGE:?BUILD=0 needs APP_IMAGE=<an image built by an earlier run>}"
export APP_IMAGE
image_id=$(docker image inspect -f '{{.Id}}' "$APP_IMAGE")
image_sha=$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$APP_IMAGE")

# 3. A known state: switches back to their seed, empty Redis, a fresh JVM from that image.
# On a fresh database volume the tables do not exist until the app's Flyway runs: start it once to migrate (the
# fresh JVM for the measurement is still created below). Without this, reset.sql failed with `relation
# "feature_flags" does not exist` before the app was ever started (found in the Phase 8 review).
schema=$("${dc[@]}" exec -T postgres psql -U discount -d discount -tAc "SELECT to_regclass('public.feature_flags') IS NOT NULL")
if [[ "$schema" != t ]]; then
  echo "run.sh: no schema yet; starting the app once so Flyway creates it"
  "${dc[@]}" up -d --no-deps --wait app
fi
"${dc[@]}" exec -T postgres psql -U discount -d discount -q -f - < load/reset.sql > /dev/null
"${dc[@]}" exec -T redis redis-cli FLUSHALL > /dev/null
# I2 Phase 7: an arm may point the app at Dragonfly (OPTS_B=-Dspring.data.redis.host=dragonfly): flush it too.
if [[ -n "$(docker ps -q -f name=infra-dragonfly-1)" ]]; then docker exec infra-dragonfly-1 redis-cli FLUSHALL > /dev/null; fi
if [[ "${RESTART:-1}" == 1 ]]; then
  "${dc[@]}" up -d --force-recreate --no-deps --wait app
fi
running=$(docker inspect -f '{{.Image}}' "$("${dc[@]}" ps -q app)")
[[ "$running" == "$image_id" ]] || refuse "the running app container is not $APP_IMAGE (RESTART=0 with a different image?)"
# shellcheck disable=SC2016  # expanded inside the container, on purpose
jvm=$("${dc[@]}" exec -T app sh -c 'echo "$JAVA_TOOL_OPTIONS"')

# 4. CPU of every container about every 5 s (docker stats takes ~2 s per sample); errors are logged, not fatal.
(set +e +o pipefail
 while :; do
   ts=$(date +%s)
   docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' | sed "s/^/$ts /" || echo "$ts SAMPLER_ERROR"
   sleep 3
 done) > "$RESULTS/$RUN-docker-stats.txt" 2>&1 &
sampler=$!
trap 'kill "$sampler" 2> /dev/null || true' EXIT

meta=(-e "META_GIT_SHA=$image_sha" -e "META_IMAGE_ID=$image_id" -e "META_APP_IMAGE=$APP_IMAGE"
      -e "META_HARNESS_SHA=$harness_sha" -e "META_HARNESS_DIRTY=$harness_dirty"
      -e "META_JAVA_TOOL_OPTIONS=$jvm" -e "META_RESTART=${RESTART:-1}" -e "META_POWER=$power"
      -e "META_BATTERY=$battery" -e "META_LOW_POWER_MODE=$lpm"
      -e "META_HOST=$(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) cores, $(( $(sysctl -n hw.memsize) / 1073741824 )) GB"
      -e "META_STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)")
k6run() {
  local name=$1; shift
  "${dc[@]}" run --rm --no-deps k6 run --quiet -o experimental-prometheus-rw --tag testid="$name" \
    -e "RUN=$name" "$@" "${meta[@]}" /scripts/evaluate.js
}

# 5. Pre-warm: a fixed NUMBER of requests (not a fixed time), so the cache holds the same users whatever RATE follows.
if [[ "${PREWARM:-1}" == 1 ]]; then
  warm=(-e MODE=prewarm)
  for v in USERS ZIPF_S PREWARM_REQS PREWARM_VUS; do
    if [[ -n "${!v:-}" ]]; then warm+=(-e "$v=${!v}"); fi
  done
  set +e; k6run "$RUN-prewarm" "${warm[@]}"; warm_exit=$?; set -e
  [[ $warm_exit == 0 || $warm_exit == 99 ]] || { echo "RESULT run validity=INVALID (pre-warm failed, k6 exit=$warm_exit)"; exit 3; }
fi

# 6. The measured run.
args=()
for v in MODE RATE WARMUP DURATION STAGES USERS ZIPF_S VUS MAX_VUS SLO_P99_MS; do
  if [[ -n "${!v:-}" ]]; then args+=(-e "$v=${!v}"); fi
done
if [[ -n "${FREEZE_MS:-}" ]]; then
  app_id=$("${dc[@]}" ps -q app)
  now() { python3 -c 'import time; print(f"{time.time():.3f}")'; }
  (sleep "${FREEZE_AT:-90}"
   t0=$(now); docker pause "$app_id" > /dev/null; t1=$(now)
   sleep "$(python3 -c "print($FREEZE_MS / 1000)")"
   docker unpause "$app_id" > /dev/null; t2=$(now)
   echo "$t0 $t1 $t2" > "$RESULTS/$RUN-freeze.txt") &
  freezer=$!
  # never leave the app paused, whatever ends this script (a later run would find a frozen container)
  trap 'kill "$sampler" "$freezer" 2> /dev/null || true; docker unpause "$app_id" > /dev/null 2>&1 || true' EXIT
fi
set +e; k6run "$RUN" ${args[@]+"${args[@]}"}; k6_exit=$?; set -e
k6_end=$(date +%s)
if [[ -n "${freezer:-}" ]]; then
  wait "$freezer" 2> /dev/null || true
  [[ -s "$RESULTS/$RUN-freeze.txt" ]] && echo "RESULT freeze injected: $(awk '{printf "pause issued %.3f, returned %.3f, unpaused %.3f (%.0f-%.0f ms)", $1, $2, $3, ($3-$2)*1000, ($3-$1)*1000}' "$RESULTS/$RUN-freeze.txt")"
fi
if [[ $k6_exit != 0 && $k6_exit != 99 ]] || [[ ! -s "$RESULTS/$RUN.json" ]]; then
  echo "RESULT run validity=INVALID (k6 exit=$k6_exit, or no summary written: aborted, crashed or bad parameters)"
  exit 3
fi
sleep 8   # one more scrape and one more docker stats sample after the last request
kill "$sampler" 2> /dev/null || true
wait "$sampler" 2> /dev/null || true   # reap it, so bash prints no "Terminated" job notice
# A JVM log asked for with APP_JAVA_OPTS='-Xlog:...:file=/tmp/jvm.log...' is kept; the next run recreates the container.
"${dc[@]}" cp app:/tmp/jvm.log "$RESULTS/$RUN-jvm.log" > /dev/null 2>&1 || true
# A JFR recording asked for with APP_JAVA_OPTS='-XX:StartFlightRecording=...,filename=/tmp/app.jfr,dumponexit=true'
# is written when the JVM exits (the JRE image has no jcmd to dump it live): stop the app gracefully, then copy it.
if [[ "${APP_JAVA_OPTS:-}" == *StartFlightRecording* ]]; then
  "${dc[@]}" stop -t 30 app > /dev/null 2>&1 || true
  "${dc[@]}" cp app:/tmp/app.jfr "$RESULTS/$RUN.jfr" > /dev/null 2>&1 || echo "run.sh: no /tmp/app.jfr in the app container"
fi

python3 load/server_stats.py "$RESULTS/$RUN.json" "$k6_end" "$RESULTS/$RUN-docker-stats.txt" > "$RESULTS/$RUN-server.json"
python3 -c 'import json,sys; [print(l) for l in json.load(open(sys.argv[1]))["lines"]]' "$RESULTS/$RUN-server.json"
python3 -c 'import json,sys; sys.exit(0 if json.load(open(sys.argv[1]))["valid"] else 3)' "$RESULTS/$RUN-server.json"
