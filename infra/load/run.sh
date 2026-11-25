#!/usr/bin/env bash
# Phase 8: one load run from a known state, with the client (k6) and server (Prometheus) numbers saved side by side.
#
#   infra/load/run.sh <run-name>
#
# Parameters are environment variables passed through to infra/k6/evaluate.js:
#   MODE (steady|ramp) RATE WARMUP DURATION STAGES USERS ZIPF_S VUS MAX_VUS SLO_P99_MS
# plus APP_JAVA_OPTS (extra JVM flags for this run's app container) and RESTART=0 (keep the running app and its JIT).
# Before each run: switches reset (infra/load/reset.sql), Redis flushed, app container recreated (a fresh JVM, so runs
# are comparable). Output in infra/k6/results/ (git-ignored): <run>.json (k6 summary), <run>-server.json (Prometheus),
# <run>-docker-stats.txt (CPU per container every 5 s, to see whether k6 itself saturated).
set -euo pipefail
RUN=${1:?usage: run.sh <run-name>}
cd "$(dirname "$0")/.."
dc=(docker compose -f docker-compose.yml --profile load)
RESULTS=k6/results
mkdir -p "$RESULTS"

"${dc[@]}" exec -T postgres psql -U discount -d discount -q -f - < load/reset.sql
"${dc[@]}" exec -T redis redis-cli FLUSHALL > /dev/null
if [[ "${RESTART:-1}" == 1 ]]; then
  "${dc[@]}" up -d --force-recreate --no-deps --wait app
fi

(while :; do
   ts=$(date +%s)
   docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' | sed "s/^/$ts /"
   sleep 5
 done) > "$RESULTS/$RUN-docker-stats.txt" 2> /dev/null &
sampler=$!
trap 'kill "$sampler" 2> /dev/null || true' EXIT

args=(-e "RUN=$RUN")
for v in MODE RATE WARMUP DURATION STAGES USERS ZIPF_S VUS MAX_VUS SLO_P99_MS; do
  if [[ -n "${!v:-}" ]]; then args+=(-e "$v=${!v}"); fi
done

set +e
"${dc[@]}" run --rm --no-deps k6 run --quiet -o experimental-prometheus-rw --tag testid="$RUN" "${args[@]}" \
  /scripts/evaluate.js
k6_exit=$?
set -e
k6_end=$(date +%s)
sleep 6   # one more scrape after the last request

python3 load/server_stats.py "$RESULTS/$RUN.json" "$k6_end" > "$RESULTS/$RUN-server.json"
python3 -c 'import json,sys; [print(l) for l in json.load(open(sys.argv[1]))["lines"]]' "$RESULTS/$RUN-server.json"
echo "RESULT k6 exit=$k6_exit (99 = a threshold failed; the numbers above are still the measurement)"
