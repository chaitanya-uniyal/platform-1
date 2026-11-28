#!/usr/bin/env bash
# Captures the REAL sample outputs the study book quotes (API responses, errors, a Kafka event, metrics, logs),
# from a disposable copy of the stack (Compose project p1fresh, ports +10000, its own volumes), so the normal local
# data is never touched. Each sample is written to samples/<name>.txt as "$ <command>" followed by its output.
#
#   docs/initiative-1-notes/source/capture_samples.sh <app-image>     e.g. platform1/discount-service:<sha>
#
# Needs Docker. The book build (build.py) only reads samples/, so the PDF can be rebuilt without Docker.
set -euo pipefail
image=${1:?usage: capture_samples.sh <app-image>}
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
out="$here/samples"
mkdir -p "$out"
project=p1fresh
export APP_IMAGE="$image"
dc=(docker compose -p "$project" -f "$repo/infra/docker-compose.yml" -f "$repo/infra/load/disposable.override.yml" --profile load)
base=http://127.0.0.1:18080
if docker compose ls -a --format json | grep -q "\"Name\":\"$project\""; then
  echo "capture_samples: project $project already exists; remove it first" >&2
  exit 2
fi
trap '"${dc[@]}" down -v --remove-orphans > /dev/null 2>&1 || true' EXIT

psql() { "${dc[@]}" exec -T postgres psql -U discount -d discount "$@"; }
# sample <name> <description> <command...>: runs the command, records it and its output
sample() {
  local name=$1 desc=$2; shift 2
  { echo "# $desc"; echo "# captured $(date '+%Y-%m-%d %H:%M:%S %Z'), app image $image"; echo "\$ $*"; "$@" 2>&1; } > "$out/$name.txt" || true
  echo "captured $name"
}
post() { curl -s -i -X POST "$base$1" -H 'Content-Type: application/json' "${@:3}" -d "$2"; }

"${dc[@]}" up -d --wait postgres redis kafka > /dev/null 2>&1
"${dc[@]}" up -d --wait app > /dev/null 2>&1        # Flyway creates the schema on this empty volume
psql -q -v n=1000 -f - < "$repo/infra/load/seed.sql" > /dev/null
psql -q -c "INSERT INTO campaigns VALUES ('demo-campaign', 10.00, 10.00, 5.00, 'ACTIVE') ON CONFLICT DO NOTHING"
bronze=$(psql -tAc "SELECT user_id FROM entitlements WHERE repeat_tier = 'BRONZE' ORDER BY user_id LIMIT 1")
silver=$(psql -tAc "SELECT user_id FROM entitlements WHERE repeat_tier = 'SILVER' ORDER BY user_id LIMIT 1")

sample migrations "Flyway history of a fresh database" psql -c "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank"
sample rules "The seeded discount rules (V2)" psql -c "SELECT rule_id, type, params, priority, enabled FROM discount_rules ORDER BY rule_id"
sample flags "The seeded feature flag (V6)" psql -c "SELECT flag_key, rollout_pct, shadow FROM feature_flags"

sample evaluate-new-user "Evaluate: an unknown user (no entitlement row) gets the first-order discount; promo-sku-1 gets the campaign" \
  post /v1/discounts/evaluate '{"userId":"brand-new-user","items":[{"productId":"p1","listPrice":19.99},{"productId":"promo-sku-1","listPrice":100.00}]}'
sample evaluate-repeat-user "Evaluate: a BRONZE repeat buyer from the synthetic seed" \
  post /v1/discounts/evaluate "{\"userId\":\"$bronze\",\"items\":[{\"productId\":\"p1\",\"listPrice\":19.99},{\"productId\":\"p2\",\"listPrice\":5.05}]}"
sample evaluate-silver-user "Evaluate: a SILVER repeat buyer" \
  post /v1/discounts/evaluate "{\"userId\":\"$silver\",\"items\":[{\"productId\":\"p1\",\"listPrice\":200.00}]}"
sample error-empty-items "Validation: an empty item list" post /v1/discounts/evaluate '{"userId":"u1","items":[]}'
sample error-negative-price "Validation: a negative price and a missing product ID" \
  post /v1/discounts/evaluate '{"userId":"u1","items":[{"productId":"p1","listPrice":-1.00},{"listPrice":2.00}]}'
sample error-sub-cent "Validation: three decimals" post /v1/discounts/evaluate '{"userId":"u1","items":[{"productId":"p1","listPrice":1.005}]}'
sample error-malformed-json "Validation: malformed JSON" post /v1/discounts/evaluate '{"userId":"u1","items":[{'
items51=$(python3 -c 'import json; print(json.dumps({"userId":"u1","items":[{"productId":f"p{i}","listPrice":1.00} for i in range(51)]}))')
sample error-too-many-items "Validation: 51 items (the limit is 50)" post /v1/discounts/evaluate "$items51"

sample redeem-first "Redemption: the first call spends" post /v1/redemptions '{"userId":"u1","campaignId":"demo-campaign","amount":2.50}' -H 'Idempotency-Key: sample-key-0001'
sample redeem-replay "Redemption: the same key again replays the original, spends nothing" post /v1/redemptions '{"userId":"u1","campaignId":"demo-campaign","amount":2.50}' -H 'Idempotency-Key: sample-key-0001'
sample redeem-conflict "Redemption: the same key with a different body is a conflict" post /v1/redemptions '{"userId":"u1","campaignId":"demo-campaign","amount":3.00}' -H 'Idempotency-Key: sample-key-0001'
sample redeem-cap "Redemption: over the per-user cap (5.00; 2.50 already spent)" post /v1/redemptions '{"userId":"u1","campaignId":"demo-campaign","amount":3.00}' -H 'Idempotency-Key: sample-key-0002'
sample redeem-unknown "Redemption: an unknown campaign" post /v1/redemptions '{"userId":"u1","campaignId":"no-such-campaign","amount":1.00}' -H 'Idempotency-Key: sample-key-0003'
sample budget-after "Campaign budget after the samples" psql -c "SELECT campaign_id, budget_total, budget_remaining, per_user_cap FROM campaigns WHERE campaign_id = 'demo-campaign'"

# Kafka: a known user places a first order; the entitlement changes and the next evaluate sees it
psql -q -c "INSERT INTO known_users (user_id) VALUES ('kafka-user') ON CONFLICT DO NOTHING"
sample kafka-before "Evaluate before the order event" post /v1/discounts/evaluate '{"userId":"kafka-user","items":[{"productId":"p1","listPrice":100.00}]}'
event='kafka-user|{"eventId":"sample-e1","userId":"kafka-user","orderId":"o-1","status":"PLACED","countableOrderCount":1,"version":1,"occurredAt":"2026-11-28T08:00:00Z"}'
sample kafka-produce "Produce one orders.placed event keyed by user ID" sh -c "echo '$event' | docker compose -p $project -f '$repo/infra/docker-compose.yml' --profile load exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:29092 --topic orders.placed --property parse.key=true --property key.separator='|'"
for _ in $(seq 1 30); do
  [[ "$(psql -tAc "SELECT count(*) FROM processed_events WHERE event_id = 'sample-e1'")" == 1 ]] && break
  sleep 1
done
sample kafka-db-after "The entitlement and the dedupe row after the event" psql -c "SELECT e.user_id, e.first_order_eligible, e.repeat_tier, e.version, p.event_id FROM entitlements e JOIN processed_events p ON p.event_id = 'sample-e1' WHERE e.user_id = 'kafka-user'"
sample kafka-after "Evaluate after the event (the cache key was evicted after the commit)" post /v1/discounts/evaluate '{"userId":"kafka-user","items":[{"productId":"p1","listPrice":100.00}]}'
sample kafka-topics "Topics the service created" "${dc[@]}" exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --list

sample redis-keys "Redis keys after the samples (entitlement cache and the budget ledger is SQL by default)" "${dc[@]}" exec -T redis redis-cli --scan --pattern '*'
sample redis-ttl "TTLs: a cached entitlement and a negative sentinel" sh -c "for k in \$(docker compose -p $project -f '$repo/infra/docker-compose.yml' --profile load exec -T redis redis-cli --scan --pattern 'ent:*' | head -3); do echo \"\$k ttl=\$(docker compose -p $project -f '$repo/infra/docker-compose.yml' --profile load exec -T redis redis-cli TTL \$k) value=\$(docker compose -p $project -f '$repo/infra/docker-compose.yml' --profile load exec -T redis redis-cli GET \$k)\"; done"
sample metrics "Selected Prometheus series from /actuator/prometheus" sh -c "curl -s $base/actuator/prometheus | grep -E '^(entitlement_cache_total|entitlement_lookups_total|discount_shadow_mismatch_total|rules_invalid|feature_flags_rollout_pct|redemptions_total|entitlement_events_total|http_server_requests_seconds_count\\{.*evaluate)' | head -40"
sample health "Readiness and liveness" sh -c "curl -s $base/actuator/health/readiness; echo; curl -s $base/actuator/health/liveness"
sample logs "Structured (ECS JSON) log lines of the prod profile, with correlation IDs" sh -c "docker compose -p $project -f '$repo/infra/docker-compose.yml' --profile load logs --no-log-prefix app 2>&1 | grep -E 'correlation|Cache|WARN|ERROR' | tail -5"

"${dc[@]}" down -v --remove-orphans > /dev/null 2>&1
trap - EXIT
echo "p1fresh volumes left: $(docker volume ls --format '{{.Name}}' | grep -c "^${project}_" || true)"
