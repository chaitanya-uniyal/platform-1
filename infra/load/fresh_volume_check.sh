#!/usr/bin/env bash
# Phase 8 audit: does run.sh work on a FRESH, EMPTY database volume? Runs it against a disposable copy of the stack
# (Compose project "p1fresh", ports +10000, its own volumes) and never touches the normal "infra" project.
#
#   infra/load/fresh_volume_check.sh <app-image>      e.g. platform1/discount-service:d57c26a7118c
#
# Steps: fingerprint the normal stack's volumes and data; refuse if p1fresh already exists; start p1fresh's
# infrastructure on empty volumes; run run.sh against it (it must find no schema, start the app to migrate, reset,
# pre-warm and measure a short run); seed it; tear down ONLY p1fresh with its volumes; fingerprint again and compare.
set -euo pipefail
image=${1:?usage: fresh_volume_check.sh <app-image>}
here="$(cd "$(dirname "$0")" && pwd)"
infra="$here/.."
project=p1fresh
fresh=(docker compose -p "$project" -f "$infra/docker-compose.yml" -f "$here/disposable.override.yml" --profile load)
normal=(docker compose -p infra -f "$infra/docker-compose.yml" --profile load)

fingerprint() {
  echo "volumes: $(docker volume inspect -f '{{.Name}} created={{.CreatedAt}}' infra_pgdata infra_promdata | tr '\n' ' ')"
  echo "database: $("${normal[@]}" exec -T postgres psql -U discount -d discount -tAc \
    "SELECT 'entitlements=' || (SELECT count(*) FROM entitlements) || ' flyway=' || (SELECT count(*) FROM flyway_schema_history) || ' redemptions=' || (SELECT count(*) FROM redemptions)")"
}

if docker compose ls -a --format json | grep -q "\"Name\":\"$project\""; then
  echo "fresh_volume_check: project $project already exists; remove it first" >&2
  exit 2
fi
before=$(fingerprint)
echo "== normal stack before: $before"
trap '"${fresh[@]}" down -v --remove-orphans > /dev/null 2>&1 || true' EXIT

echo "== $project: infrastructure on empty volumes"
"${fresh[@]}" up -d --wait postgres redis kafka prometheus grafana 2>&1 | tail -2
docker volume ls --format '{{.Name}}' | grep "^${project}_"
echo "== $project: tables before run.sh: $("${fresh[@]}" exec -T postgres psql -U discount -d discount -tAc \
  "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public'")"

echo "== $project: run.sh (BUILD=0, a short run)"
set +e
COMPOSE_PROJECT_NAME=$project COMPOSE_OVERRIDE="$here/disposable.override.yml" PROMETHEUS_URL=http://localhost:19090 \
  ALLOW_FOREIGN=1 BUILD=0 APP_IMAGE="$image" MODE=steady RATE=100 WARMUP=10s DURATION=40s PREWARM_REQS=2000 \
  "$here/run.sh" fresh-volume-1
code=$?
set -e
echo "== run.sh exit=$code (0 VALID, 3 INVALID, 2 refused)"
echo "== $project: after run.sh: $("${fresh[@]}" exec -T postgres psql -U discount -d discount -tAc \
  "SELECT 'tables=' || (SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public') || ' flyway=' || (SELECT count(*) FROM flyway_schema_history WHERE success) || ' flags=' || (SELECT count(*) FROM feature_flags)")"
echo "== $project: seed (n=10000)"
"${fresh[@]}" exec -T postgres psql -U discount -d discount -q -v n=10000 -f - < "$here/seed.sql"
echo "== $project: entitlements after seed: $("${fresh[@]}" exec -T postgres psql -U discount -d discount -tAc 'SELECT count(*) FROM entitlements')"

echo "== $project: tear down (only this project, with its volumes)"
"${fresh[@]}" down -v --remove-orphans 2>&1 | tail -3
trap - EXIT
left=$(docker volume ls --format '{{.Name}}' | grep -c "^${project}_" || true)
echo "== $project volumes left: $left"
after=$(fingerprint)
echo "== normal stack after:  $after"
if [[ "$before" == "$after" ]]; then echo "== normal stack UNCHANGED"; else echo "== normal stack CHANGED" >&2; exit 1; fi
exit "$code"
