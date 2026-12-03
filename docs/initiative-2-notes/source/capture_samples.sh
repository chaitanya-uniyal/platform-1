#!/usr/bin/env bash
# Captures the REAL sample outputs the Initiative 2 study book quotes: the migration's switches and the guards that
# refuse unsafe steps, the toolkit commands (seed, scylla-migrate, backfill, parity, reconcile, decommission), the
# evaluate API served by PostgreSQL and by ScyllaDB, the 503s, the outbox, both cache tiers, metrics and the schema.
# It walks the whole migration once, on a disposable copy of the stack (Compose project p2notes, host ports +20000,
# its own volumes), so the normal local data is never touched. Each sample is written to samples/<name>.txt as
# "$ <command>" followed by its output; the schema snapshot goes to data/schema-*.tsv.
#
#   docs/initiative-2-notes/source/capture_samples.sh <app-image> <toolkit-jar>
#   e.g.  ... platform1/discount-service:aef2098 <worktree>/migration-toolkit/target/migration-toolkit-0.1.0-SNAPSHOT.jar
#
# Shortened on purpose (and said so in each sample's header): flip-safety-window (24 hours shipped) and
# switch-propagation (30 seconds shipped), so the walk takes minutes. The data is SYNTHETIC (2,000 seeded users).
# Needs Docker. build.py only reads samples/ and data/, so the PDF can be rebuilt without Docker.
set -euo pipefail
image=${1:?usage: capture_samples.sh <app-image> <toolkit-jar>}
jar=${2:?usage: capture_samples.sh <app-image> <toolkit-jar>}
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
out="$here/samples"
data="$here/data"
mkdir -p "$out" "$data"
project=p2notes
export APP_IMAGE="$image"
export APP_JAVA_OPTS="-Xms256m -Xmx768m -Dcache.dragonfly.host=dragonfly -Dbudget.ledger=redis"
dc=(docker compose -p "$project" -f "$repo/infra/docker-compose.yml" -f "$here/notes.override.yml"
    --profile load --profile scylla --profile dragonfly)
base=http://127.0.0.1:28080
snapdir="$(mktemp -d -t p2notes-snapshots)"
if docker compose ls -a --format json | grep -q "\"Name\":\"$project\""; then
  echo "capture_samples: project $project already exists; remove it first" >&2
  exit 2
fi
cleanup() { "${dc[@]}" down -v --remove-orphans > /dev/null 2>&1 || true; rm -rf "$snapdir"; }
trap cleanup EXIT

psql() { "${dc[@]}" exec -T postgres psql -U discount -d discount "$@"; }
cqlsh() { "${dc[@]}" exec -T scylla cqlsh "$@"; }
cql() { cqlsh -e "$1"; }
redis-cli() { "${dc[@]}" exec -T redis redis-cli "$@"; }
dragonfly-cli() { "${dc[@]}" exec -T dragonfly redis-cli "$@"; }
# sample <name> <description> <command...>: runs the command, records it and its output
sample() {
  local name=$1 desc=$2; shift 2
  { echo "# $desc"; echo "# captured $(date '+%Y-%m-%d %H:%M:%S %Z'), app image $image"; echo "\$ $*"; "$@" 2>&1; } > "$out/$name.txt" || true
  echo "captured $name"
}
body() { echo "{\"userId\":\"$1\",\"items\":[{\"productId\":\"p1\",\"listPrice\":100.00},{\"productId\":\"promo-sku-1\",\"listPrice\":40.00}]}"; }
evaluate() { curl -s -i -X POST $base/v1/discounts/evaluate -H 'Content-Type: application/json' -d "$(body "$1")"; }
# the toolkit in a container on the stack's network, as the drills run it (infra/drills/lib.sh)
toolkit() {
  docker run --rm --network "${project}_default" -v "$jar":/app.jar:ro -v "$snapdir":/snapshots \
    -e DB_URL=jdbc:postgresql://postgres:5432/discount -e DB_USER=discount -e DB_PASSWORD=discount \
    -e SCYLLA_CONTACT_POINTS=scylla:9042 eclipse-temurin:21.0.8_9-jre-noble \
    java -Xmx512m -jar /app.jar "$@" --decommission.snapshot-dir=/snapshots 2>&1 |
    grep -E ' c\.p\.[a-z]' | grep -v 'starting$' |
    sed -E 's/^[0-9TZ:.+-]+ +([A-Z]+) [0-9]+ --- \[[^]]*\] \[[^]]*\] \[[^]]*\] [a-z.]*\.([A-Za-z]+) *: /\1 \2: /' | cut -c1-700
  return "${PIPESTATUS[0]}"
}
migration-toolkit() { local rc=0; toolkit "$@" || rc=$?; echo "(process exit code $rc)"; }
setting() { psql -c "UPDATE migration_settings SET setting_value = '$2', updated_at = now() WHERE setting_key = '$1'"; }
reads() { psql -c "UPDATE feature_flags SET rollout_pct = $1, updated_at = now() WHERE flag_key = 'new-store-reads'"; }
# wait until the app itself reports the strategy (its gauge, read as drill 5 reads it), then 1 s more: a switch is
# not instant (V15)
wait_strategy() {
  for _ in $(seq 1 60); do
    [[ "$(python3 "$repo/infra/cutover/metrics.py" value "$base/actuator/prometheus" entitlement_write_strategy strategy="$1" 2>/dev/null)" == 1 ]] && { sleep 1; return 0; }
    sleep 0.5
  done
  echo "the app never reported strategy $1" >&2; return 1
}
produce() {   # produce <user> <event-id> <version> <countable>
  echo "$1|{\"eventId\":\"$2\",\"userId\":\"$1\",\"orderId\":\"o-$2\",\"status\":\"PLACED\",\"countableOrderCount\":$4,\"version\":$3,\"occurredAt\":\"2026-12-03T08:00:00Z\"}" |
    "${dc[@]}" exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:29092 --topic orders.placed \
      --property parse.key=true --property key.separator='|'
}
wait_event() {
  for _ in $(seq 1 120); do [[ "$(psql -tAc "SELECT count(*) FROM processed_events WHERE event_id = '$1'")" == 1 ]] && return 0; sleep 0.5; done
  echo "event $1 not processed after 60 s; app log:" >&2
  "${dc[@]}" logs --no-log-prefix app 2>&1 | python3 -c 'import json,sys
for l in sys.stdin:
    try: j = json.loads(l)
    except ValueError: continue
    if j["log"]["level"] in ("WARN", "ERROR"): print(j["log"]["level"], j["log"]["logger"], j.get("message", "")[:300], j.get("error", {}).get("message", "")[:300])' | tail -8 >&2
  return 1
}
both_stores() {   # both_stores <user>: the row in PostgreSQL and in ScyllaDB
  psql -c "SELECT user_id, first_order_eligible, repeat_tier, version FROM entitlements WHERE user_id = '$1'"
  cql "SELECT user_id, first_order_eligible, repeat_tier, version, writetime(version) FROM discount.entitlements WHERE user_id = '$1'"
}

# ---------------------------------------------------------------------------------------------------------- start
"${dc[@]}" up -d --wait postgres redis kafka scylla dragonfly > /dev/null 2>&1
"${dc[@]}" exec -T redis redis-cli CONFIG SET maxmemory-policy allkeys-lru > /dev/null   # for the ledger 503 sample
"${dc[@]}" up -d --wait app > /dev/null 2>&1           # Flyway V1..V15 on this empty volume
sample migrations "Flyway history of a fresh database (V8-V15 are Initiative 2)" psql -c "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank"
sample settings-initial "The migration's switches as Flyway ships them (V8, V12-V15)" psql -c "SELECT setting_key, setting_value FROM migration_settings ORDER BY setting_key" -c "SELECT flag_key, rollout_pct, shadow FROM feature_flags ORDER BY flag_key" -c "SELECT * FROM old_store_state"

# schema snapshot for the LLD chapter (the same queries as the Initiative 1 notes, plus triggers)
psql -tA -F $'\t' -c "SELECT table_name, ordinal_position, column_name, CASE WHEN data_type = 'numeric' THEN 'numeric(' || numeric_precision || ',' || numeric_scale || ')' WHEN data_type = 'character varying' THEN 'varchar' ELSE data_type END, is_nullable, coalesce(column_default, '') FROM information_schema.columns WHERE table_schema = 'public' ORDER BY table_name, ordinal_position" > "$data/schema-columns.tsv"
psql -tA -F $'\t' -c "SELECT conrelid::regclass, conname, regexp_replace(pg_get_constraintdef(oid), '\s+', ' ', 'g') FROM pg_constraint WHERE connamespace = 'public'::regnamespace ORDER BY conrelid::regclass::text, conname" > "$data/schema-constraints.tsv"
psql -tA -F $'\t' -c "SELECT tablename, indexname, indexdef FROM pg_indexes WHERE schemaname = 'public' ORDER BY tablename, indexname" > "$data/schema-indexes.tsv"
psql -tA -F $'\t' -c "SELECT c.relname, t.tgname, p.proname, regexp_replace(pg_get_triggerdef(t.oid), '\s+', ' ', 'g') FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_proc p ON p.oid = t.tgfoid WHERE NOT t.tgisinternal ORDER BY c.relname, t.tgname" > "$data/schema-triggers.tsv"
psql -tA -F $'\t' -c "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank" > "$data/schema-flyway.tsv"

sample scylla-migrate "scylla-migrate: creates the keyspace and applies CQL V1-V3 (a second run applies nothing)" migration-toolkit scylla-migrate
sample scylla-migrate-again "scylla-migrate a second time" migration-toolkit scylla-migrate
sample cql-schema "The ScyllaDB tables and the CQL migration history" cqlsh -e "DESCRIBE TABLE discount.entitlements; SELECT version, description, checksum FROM discount.schema_history;"
sample seed "seed: 2,000 SYNTHETIC users with Zipf-skewed activity (COPY, one transaction)" migration-toolkit seed --seed.users=2000 --seed.as-of=2026-12-03T00:00:00Z
sample seed-refused "seed again without --seed.replace: refused (exit code 3)" migration-toolkit seed --seed.users=2000 --seed.as-of=2026-12-03T00:00:00Z

u1=usr-0001; u2=usr-0002; u3=usr-0003; u4=usr-0004; u5=usr-0005; u6=usr-0006   # 2,000 users: IDs have 4 digits
# ---------------------------------------------------------------------------------------------------------- OLD_ONLY
sample evaluate-postgres "Evaluate under OLD_ONLY: the entitlement comes from PostgreSQL (through the Redis cache)" curl -s -i -X POST $base/v1/discounts/evaluate -H Content-Type:application/json -d "$(body $u1)"
sample guard-reads-old-only "Guard (V12): no reads from ScyllaDB while nothing writes it" reads 10
sample guard-delete-setting "Guard (V14): a switch row cannot be deleted" psql -c "DELETE FROM migration_settings WHERE setting_key = 'entitlement-write-strategy'"

# ---------------------------------------------------------------------------------------------------------- DUAL_OLD_PRIMARY
sample strategy-dual-old "Switch to DUAL_OLD_PRIMARY (a row update; every instance picks it up within about 5 s)" setting entitlement-write-strategy DUAL_OLD_PRIMARY
wait_strategy DUAL_OLD_PRIMARY
sample backfill "backfill: keyset pages, rate limit, checkpoint after each page" migration-toolkit backfill
sample backfill-verify "backfill-verify: counts plus a random sample" migration-toolkit backfill-verify
sample cql-checkpoint "The backfill checkpoint row (CQL V2 + V3)" cql "SELECT job_id, owner, last_key, rows_copied, pages, status, safe_key, safe_rows_copied FROM discount.backfill_checkpoint"
sample guard-raise-no-scan "Guard (V12): raising the read percentage needs a parity-scan PASS" reads 10
sample parity-scan "parity-scan: every key both ways, then a recheck; exit 0 = PASS, recorded in parity_scan_runs" migration-toolkit parity-scan
sample parity-scan-runs "The recorded verdict (the database's clock)" psql -c "SELECT run_id, verdict, keys_old, keys_new, mismatches, unchecked, keyspace, finished_at - started_at AS took FROM parity_scan_runs ORDER BY run_id"
produce $u2 notes-e1 1000000001 7; wait_event notes-e1
for _ in $(seq 1 60); do [[ "$(psql -tAc 'SELECT count(*) FROM entitlement_outbox')" == 0 ]] && break; sleep 0.5; done   # the after-commit write
sample event-dual-old "An order event under DUAL_OLD_PRIMARY: PostgreSQL + outbox in one transaction, ScyllaDB after the commit" both_stores $u2
"${dc[@]}" pause scylla > /dev/null
produce $u3 notes-e2 1000000002 2; wait_event notes-e2
sample outbox-owed "ScyllaDB paused: the event still commits to PostgreSQL, and the write owed to ScyllaDB waits in the outbox" psql -c "SELECT outbox_id, user_id, version, attempts, next_attempt_at > now() AS backing_off, left(last_error, 60) AS last_error FROM entitlement_outbox"
"${dc[@]}" unpause scylla > /dev/null
for _ in $(seq 1 60); do [[ "$(psql -tAc 'SELECT count(*) FROM entitlement_outbox')" == 0 ]] && break; sleep 1; done
drained() { psql -c "SELECT count(*) AS owed FROM entitlement_outbox"; cql "SELECT user_id, version FROM discount.entitlements WHERE user_id = '$1'"; }
sample outbox-drained "ScyllaDB back: the relay delivered the owed write" drained $u3
sample reads-100 "Raise new-store-reads 0 -> 100 after the PASS (shadow on)" psql -c "UPDATE feature_flags SET rollout_pct = 100, shadow = true, updated_at = now() WHERE flag_key = 'new-store-reads'"
sleep 7
curl -s -o /dev/null -X POST $base/v1/discounts/evaluate -H Content-Type:application/json -d "$(body usr-0010)"   # this request triggers the
sleep 1                                                                                                       # flag reload (it still sees 0%)
sample evaluate-scylla "Evaluate at 100%: the same request shape, the entitlement now from ScyllaDB" curl -s -i -X POST $base/v1/discounts/evaluate -H Content-Type:application/json -d "$(body $u4)"
storereads() { curl -s $base/actuator/prometheus | grep -E '^entitlement_store_read_seconds_count'; }
sample store-reads "Which store served the cache misses so far (the app's per-store timer)" storereads
sample redis-namespaces "One cache namespace per store (Phase 6): ent:v1:<user> = PostgreSQL, ent:scylla:v1:<user> = ScyllaDB" redis-cli --scan --pattern 'ent:*'

# ---------------------------------------------------------------------------------------------------------- cache tiers
sample cache-both "Cache writes to BOTH tiers; the operator states the new tier is fresh in the same transaction (V13)" psql -c "BEGIN" -c "SET LOCAL cache.target_fresh = 'flushed'" -c "UPDATE migration_settings SET setting_value = 'BOTH', updated_at = now() WHERE setting_key = 'cache-writes'" -c "COMMIT"
sample guard-cache-both-no-statement "Guard (V13): back to REDIS_ONLY (allowed at 0%), then entering BOTH without the freshness statement" psql -c "UPDATE migration_settings SET setting_value = 'REDIS_ONLY' WHERE setting_key = 'cache-writes'" -c "UPDATE migration_settings SET setting_value = 'BOTH' WHERE setting_key = 'cache-writes'"
psql -c "BEGIN" -c "SET LOCAL cache.target_fresh = 'flushed'" -c "UPDATE migration_settings SET setting_value = 'BOTH' WHERE setting_key = 'cache-writes'" -c "COMMIT" > /dev/null
psql -c "UPDATE feature_flags SET rollout_pct = 100, updated_at = now() WHERE flag_key = 'cache-dragonfly-reads'" > /dev/null
sleep 7
evaluate $u5 > /dev/null
tiers() { echo "redis:"; redis-cli --scan --pattern "ent:*$1"; echo "dragonfly:"; dragonfly-cli --scan --pattern "ent:*$1"; }
sample cache-tiers "A miss under BOTH fills both tiers; reads at 100% go to Dragonfly" tiers $u5

# ---------------------------------------------------------------------------------------------------------- the flip
sample guard-new-only-from-dual-old "Guard (V14): NEW_ONLY only after the flip (DUAL_NEW_PRIMARY)" setting entitlement-write-strategy NEW_ONLY
setting entitlement-write-strategy DUAL_NEW_PRIMARY > /dev/null
wait_strategy DUAL_NEW_PRIMARY
sample guard-new-only-window "Guard (V14): NEW_ONLY only after flip-safety-window (24 hours as shipped)" setting entitlement-write-strategy NEW_ONLY
setting flip-safety-window '20 seconds' > /dev/null
setting switch-propagation '5 seconds' > /dev/null
produce $u2 notes-e3 1000000003 8; wait_event notes-e3
sample event-dual-new "An event under DUAL_NEW_PRIMARY: ScyllaDB first, then PostgreSQL, in the event's transaction" both_stores $u2
sleep 20
sample parity-scan-2 "parity-scan during the reverse dual writes (flip-safety-window shortened to 20 seconds for the sample)" migration-toolkit parity-scan
sample new-only "NEW_ONLY accepted: window passed, a PASS started after the flip" setting entitlement-write-strategy NEW_ONLY
wait_strategy NEW_ONLY
produce $u2 notes-e4 1000000004 9; wait_event notes-e4
sample event-new-only "An event under NEW_ONLY: only ScyllaDB is written" both_stores $u2
sample guard-reads-new-only "Guard (V12): no read may go back to PostgreSQL while nothing writes it" reads 50
"${dc[@]}" pause scylla > /dev/null
sample evaluate-503 "Evaluate under NEW_ONLY with ScyllaDB paused: nothing to fall back to, 503 problem+json" curl -s -i -X POST $base/v1/discounts/evaluate -H Content-Type:application/json -d "$(body $u6)"
"${dc[@]}" unpause scylla > /dev/null
psql -c "INSERT INTO campaigns VALUES ('demo-campaign', 10.00, 10.00, 5.00, 'ACTIVE') ON CONFLICT DO NOTHING" > /dev/null
sample redeem-503 "Redemption with the Redis ledger on an evicting Redis (open-issue sweep): nothing spent, 503" curl -s -i -X POST $base/v1/redemptions -H Content-Type:application/json -H Idempotency-Key:notes-key-0001 -d '{"userId":"usr-0007","campaignId":"demo-campaign","amount":2.50}'
metrics() { curl -s $base/actuator/prometheus | grep -E '^(entitlement_write_strategy|entitlement_store_read_seconds_count|entitlement_store_read_fallbacks_total|entitlement_read_shadow_(comparisons|errors)|entitlement_dualwrite_new_total|entitlement_outbox_(pending|delivered_total|oldest)|entitlement_store_new_connected|entitlement_cache_tier|cache_writes|entitlement_cache_total)' | sort; }
sample app-metrics "Selected Initiative 2 series from the app's /actuator/prometheus" metrics

# ---------------------------------------------------------------------------------------------------------- decommission
sleep 5
sample decommission-snapshot "decommission-snapshot: a verified gzip CSV of the old store (switch-propagation shortened to 5 s)" migration-toolkit decommission-snapshot
sample decommission-delete-no-id "decommission-delete without naming the snapshot: refused (exit code 2)" migration-toolkit decommission-delete
sample decommission-delete "decommission-delete: re-hash, compare under a lock, TRUNCATE" migration-toolkit decommission-delete --decommission.snapshot-id=1
sample guard-while-deleted "Guard (V14): while PostgreSQL's rows are deleted, no strategy that writes them" setting entitlement-write-strategy DUAL_NEW_PRIMARY
sample decommission-purge-early "decommission-purge before the retention: refused" migration-toolkit decommission-purge --decommission.snapshot-id=1
sample old-store-snapshots "The snapshot record (V14): its times and retention are set by the database" psql -c "SELECT snapshot_id, row_count, max_version, left(sha256, 16) AS sha256, bytes, retain_until - taken_at AS kept, purged_at FROM old_store_snapshots" -c "SELECT strategy_since, behind_since, deleted_at, deleted_snapshot FROM old_store_state"
sample decommission-restore "decommission-restore: the way back, until the purge" migration-toolkit decommission-restore

# ---------------------------------------------------------------------------------------------------------- the way back
setting entitlement-write-strategy DUAL_NEW_PRIMARY > /dev/null
wait_strategy DUAL_NEW_PRIMARY
sample guard-rollback-behind "Guard (V14): after NEW_ONLY, reads go back only after reconcile and a PASS" reads 0
sample reconcile "reconcile under DUAL_NEW_PRIMARY: copies what PostgreSQL missed (ScyllaDB -> PostgreSQL)" migration-toolkit reconcile --reconcile.repair=true
sleep 6
sample parity-scan-3 "parity-scan after the reconcile (it started switch-propagation after the change)" migration-toolkit parity-scan
sample rollback "The rollback is now accepted" reads 0
sample old-store-state-after "old_store_state after the way back" psql -c "SELECT strategy_since, behind_since, written_again_at, deleted_at FROM old_store_state"

# the toolkit's own /metrics endpoint (JDK HttpServer, port 9464) while parity-sample runs
docker run -d --name p2notes-sampler --network "${project}_default" -p 127.0.0.1:29464:9464 -v "$jar":/app.jar:ro \
  -e DB_URL=jdbc:postgresql://postgres:5432/discount -e DB_USER=discount -e DB_PASSWORD=discount \
  -e SCYLLA_CONTACT_POINTS=scylla:9042 eclipse-temurin:21.0.8_9-jre-noble \
  java -Xmx512m -jar /app.jar parity-sample --parity.sample.duration=25s --toolkit.metrics.address=0.0.0.0 > /dev/null
sleep 18
tmetrics() { curl -s http://127.0.0.1:29464/metrics | grep -E '^parity_sample_(keys|mismatches|suspects|clean_seconds|unchecked|errors|recheck)' | sort | head -30; }
sample toolkit-metrics "GET /metrics of a running parity-sample (selected series)" tmetrics
docker wait p2notes-sampler > /dev/null
slog() { docker logs p2notes-sampler 2>&1 | grep -o 'RESULT.*' | cut -c1-600; }
sample parity-sample "parity-sample's RESULT line after its 25 s" slog
docker rm p2notes-sampler > /dev/null

cleanup
trap - EXIT
echo "p2notes volumes left: $(docker volume ls --format '{{.Name}}' | grep -c "^${project}_" || true)"
