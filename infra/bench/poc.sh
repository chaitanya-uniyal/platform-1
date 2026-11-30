#!/usr/bin/env bash
# Proof-of-concept benchmark runner (Initiative 2, Phase 2). One store, one or more target rates, one result line each.
#   infra/bench/poc.sh <run-name> <postgres|cassandra|scylla|scylla-lwt> <rate> [<rate> ...]
# Before: the store is up through infra/bench/bench.override.yml and loaded (postgres: `seed`; CQL stores: `bench-load`);
# the other CQL candidate is stopped; `mvn -B -q -pl migration-toolkit package -DskipTests` has built the jar.
# Env: WARMUP (default 20s), DURATION (40s), WORKERS (64), READ_SHARE (0.95).
# Output: infra/bench/results/<run-name>.txt (git-ignored); keep the runs that matter in docs/data/.
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
RUN="$1"; STORE="$2"; shift 2
WARMUP="${WARMUP:-20s}"; DURATION="${DURATION:-40s}"; WORKERS="${WORKERS:-64}"; READ_SHARE="${READ_SHARE:-0.95}"
JAR="$REPO/migration-toolkit/target/migration-toolkit-0.1.0-SNAPSHOT.jar"
OUT="$REPO/infra/bench/results"; mkdir -p "$OUT"; FILE="$OUT/$RUN.txt"
case "$STORE" in
  postgres)          SVC=postgres;  CQL=scylla:9042 ;;
  cassandra)         SVC=cassandra; CQL=cassandra:9042 ;;
  scylla|scylla-lwt) SVC=scylla;    CQL=scylla:9042 ;;
  *) echo "unknown store $STORE" >&2; exit 2 ;;
esac
CONTAINER="infra-$SVC-1"
docker inspect -f '{{.State.Health.Status}}' "$CONTAINER" | grep -q healthy || { echo "$CONTAINER is not healthy" >&2; exit 2; }
SHA="$(git -C "$REPO" rev-parse --short HEAD)"
DIRTY="$(git -C "$REPO" status --porcelain -- migration-toolkit infra | wc -l | tr -d ' ')"
secs() { echo "${1%s}"; }

for RATE in "$@"; do
  STATS="$(mktemp)"
  # Store CPU over the measured window only: start sampling after the warm-up, stop when the client exits.
  ( sleep "$(secs "$WARMUP")"; while true; do docker stats --no-stream --format '{{.CPUPerc}}' "$CONTAINER" >> "$STATS"; done ) &
  SAMPLER=$!
  LINE="$(docker run --rm --network infra_default --cpuset-cpus 5-9 --memory 2g \
      -v "$JAR":/app.jar:ro eclipse-temurin:21.0.8_9-jre-noble \
      java -Xms1g -Xmx1g -XX:ActiveProcessorCount=5 -jar /app.jar bench \
      --bench.store="$STORE" --bench.rate="$RATE" --bench.warmup="$WARMUP" --bench.duration="$DURATION" \
      --bench.workers="$WORKERS" --bench.read-share="$READ_SHARE" --bench.cql-contact-point="$CQL" \
      --spring.datasource.url=jdbc:postgresql://postgres:5432/discount \
      --spring.datasource.username=discount --spring.datasource.password=discount \
      --seed.as-of=2026-11-30T00:00:00Z 2>&1 | grep -o 'RESULT store=.*' || true)"
  kill "$SAMPLER" 2>/dev/null; wait "$SAMPLER" 2>/dev/null || true
  CPU="$(tr -d '%' < "$STATS" | awk '{s+=$1; n++} END {if (n) printf "%.0f", s/n; else print "NA"}')"
  rm -f "$STATS"
  echo "${LINE:-RESULT store=$STORE target=$RATE FAILED (no result line)} storeCpu=${CPU}% (200% = both cores) code=$SHA harness_dirty=$DIRTY at=$(date '+%Y-%m-%dT%H:%M:%S%z')" | tee -a "$FILE"
done
