#!/usr/bin/env bash
# Parity drill (Initiative 2, Phase 5) on the local stack, quiet stores (no service, no events):
#   0. gate:     parity-scan must PASS before anything is injected
#   1. baseline: parity-sample on equal stores                                    -> expect 0 mismatches
#   2. frequent: ~0.09% of rows made stale (PostgreSQL moves on, ScyllaDB does not: a lost dual write)
#                                                                                  -> the sampled ratio ~ the injected share
#   3. repair:   reconcile --reconcile.repair=true                                 -> the sampler is clean again
#   4. rare:     7 stale rows + 5 rows only in ScyllaDB                            -> the sampler most likely misses them;
#                parity-scan must find exactly those 12
#   5. cleanup:  repair, delete the strays, parity-scan PASS
# usage: JAR=<migration-toolkit jar> infra/parity/parity_drill.sh <run-name>
# Needs: postgres, scylla, prometheus healthy; the stores equal (Phase 4 end state); Flyway V9 applied (start
# discount-service once); nothing on 9464/9465.
# Phase lengths: BASE_S (180), FREQ_S (300), RARE_S (600). Output: infra/parity/results/<run-name>/ (git-ignored).
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
RUN="$1"; OUT="$REPO/infra/parity/results/$RUN"; mkdir -p "$OUT"
JAR="${JAR:-$REPO/migration-toolkit/target/migration-toolkit-0.1.0-SNAPSHOT.jar}"
BASE_S="${BASE_S:-180}"; FREQ_S="${FREQ_S:-300}"; RARE_S="${RARE_S:-600}"
JAVA_HOME=$(/usr/libexec/java_home -v 21); export JAVA_HOME
FREQUENT="abs(hashtext(user_id)) % 1000 = 0"      # deterministic, about 0.09% of the 5.6 million users
RARE="abs(hashtext(user_id)) % 500000 = 7"        # deterministic, 7 users, disjoint from FREQUENT
# Stray IDs are new in every run: the cleanup removes them with a plain DELETE, whose tombstone carries the server clock
# (~1.7e15) and would hide a later "USING TIMESTAMP 1" insert of the same ID forever (drill-2 hit exactly that).
STRAY="drill-$RUN-stray"
STRAYS="'$STRAY-1','$STRAY-2','$STRAY-3','$STRAY-4','$STRAY-5'"

say() { echo "DRILL $(date '+%H:%M:%S') $*" | tee -a "$OUT/drill.txt"; }
psql() { docker exec infra-postgres-1 psql -U discount -d discount -tAc "$1"; }
cql() { docker exec infra-scylla-1 cqlsh -e "$1"; }
toolkit() { "$JAVA_HOME/bin/java" -jar "$JAR" "$@" --spring.profiles.active=local; }
# Exact counter values from the sampler's own endpoint (no Prometheus extrapolation).
snap() { curl -sf 127.0.0.1:9464/metrics | grep -E '^parity_sample_' > "$OUT/metrics-$1.txt"; }
total() { awk -v m="$2" '$1 ~ "^"m"({|$)" {s+=$2} END {printf "%d", s}' "$OUT/metrics-$1.txt"; }
delta() { echo $(( $(total "$2" "$3") - $(total "$1" "$3") )); }
promq() {   # python3 on macOS is 3.9: no backslashes inside f-string expressions
  curl -s --data-urlencode "query=$1" 127.0.0.1:9090/api/v1/query | python3 -c '
import json, sys
r = json.load(sys.stdin)["data"]["result"]
print(" ".join("%s=%.6f" % (x["metric"].get("class", "all"), float(x["value"][1])) for x in r) or "none")'; }
scan() {   # scan <name>: full scan, no rate limit; prints the RESULT line, returns the exit code
  local rc=0; toolkit parity-scan --parity.rows-per-second=1000000 --toolkit.metrics.port=9465 > "$OUT/$1.log" 2>&1 || rc=$?
  grep -o 'RESULT parity-scan.*' "$OUT/$1.log" | tee -a "$OUT/drill.txt"; return $rc; }
repair() {
  local rc=0; toolkit reconcile --reconcile.repair=true --backfill.rows-per-second=1000000 --toolkit.metrics.port=9465 \
    > "$OUT/$1.log" 2>&1 || rc=$?
  grep -o 'RESULT reconcile.*' "$OUT/$1.log" | tee -a "$OUT/drill.txt" || true; say "reconcile exit code $rc"; }

say "code $(git -C "$REPO" rev-parse --short HEAD) harness_dirty=$(git -C "$REPO" status --porcelain -- migration-core migration-toolkit infra | wc -l | tr -d ' ') jar=$JAR"
say "rows: postgres=$(psql 'SELECT count(*) FROM entitlements') frequent-set=$(psql "SELECT count(*) FROM entitlements WHERE $FREQUENT") rare-set=$(psql "SELECT count(*) FROM entitlements WHERE $RARE")"
psql "SELECT user_id FROM entitlements WHERE $RARE ORDER BY user_id" > "$OUT/rare-users.txt"
[ "$(psql "SELECT count(*) FROM pg_indexes WHERE indexname = 'entitlements_user_hash_idx'")" = 1 ] \
  || { say "index entitlements_user_hash_idx missing: start discount-service once (Flyway V9)"; exit 1; }

say "0. gate: full scan before anything is injected"
T0=$(date +%s)
if scan scan-0-gate; then say "gate PASS in $(( $(date +%s) - T0 )) s"; else say "gate FAILED: stores not equal, stopping"; exit 1; fi

DUR=$(( BASE_S + FREQ_S + RARE_S + 400 ))
toolkit parity-sample --parity.sample.duration="${DUR}s" > "$OUT/sample.log" 2>&1 &
SAMPLER=$!; trap 'kill $SAMPLER 2>/dev/null || true' EXIT
T=0; until curl -sf 127.0.0.1:9464/metrics > /dev/null; do sleep 1; T=$((T+1)); [ $T -lt 60 ] || { say "sampler did not start"; exit 1; }; done
snap start; say "1. baseline: parity-sample running (pid $SAMPLER, ${DUR}s max), equal stores for ${BASE_S}s"
sleep "$BASE_S"; snap base
say "baseline: keys=$(delta start base parity_sample_keys_total) suspects=$(delta start base parity_sample_suspects_total) mismatches=$(delta start base parity_sample_mismatches_total) clean_seconds=$(total base parity_sample_clean_seconds)"

N=$(psql "WITH u AS (UPDATE entitlements SET version = version + 1, updated_at = now() WHERE $FREQUENT RETURNING 1) SELECT count(*) FROM u")
say "2. frequent: $N rows made stale in ScyllaDB (PostgreSQL version + 1); sampling for ${FREQ_S}s"
sleep 15; snap freq-start          # the first suspects of the injected rows are confirmed after the 10 s recheck delay
sleep $(( FREQ_S - 15 )); snap freq
K=$(delta freq-start freq parity_sample_keys_total); M=$(delta freq-start freq parity_sample_mismatches_total)
say "frequent: keys=$K mismatches=$M ratio=$(python3 -c "print(f'{$M/$K:.6f}')") injected_share=$(python3 -c "print(f'{$N/5599962:.6f}')") transient=$(delta freq-start freq parity_sample_transient_total) clean_seconds=$(total freq parity_sample_clean_seconds)"
say "prometheus parity:sample_mismatch_ratio:rate5m = $(promq 'parity:sample_mismatch_ratio:rate5m')"
say "prometheus by class = $(promq 'parity:sample_mismatch_ratio_by_class:rate5m > 0')"
say "prometheus alerts firing: $(curl -s 127.0.0.1:9090/api/v1/alerts | python3 -c 'import json,sys; print([a["labels"]["alertname"] for a in json.load(sys.stdin)["data"]["alerts"] if a["state"]=="firing"])')"

say "3. repair"; repair reconcile-1
sleep 60; snap repaired
say "after repair: mismatches in the last 45 s=$(delta freq repaired parity_sample_mismatches_total) (suspects found before the repair may still confirm) clean_seconds=$(total repaired parity_sample_clean_seconds)"

R=$(psql "WITH u AS (UPDATE entitlements SET version = version + 1, updated_at = now() WHERE $RARE RETURNING 1) SELECT count(*) FROM u")
for i in 1 2 3 4 5; do
  cql "INSERT INTO discount.entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at) VALUES ('$STRAY-$i', false, 'NONE', 1, '2026-11-30 12:00:00+0000') USING TIMESTAMP 1"
done
snap rare-start
say "4. rare: $R rows stale + 5 rows only in ScyllaDB; sampling for ${RARE_S}s"
sleep "$RARE_S"; snap rare
say "strays visible in ScyllaDB: $(cql "SELECT count(*) FROM discount.entitlements WHERE user_id IN ($STRAYS)" | sed -n 4p | tr -d ' ') of 5"
say "rare: keys=$(delta rare-start rare parity_sample_keys_total) mismatches=$(delta rare-start rare parity_sample_mismatches_total) suspects=$(delta rare-start rare parity_sample_suspects_total)"
T0=$(date +%s); scan scan-1-rare && RC=0 || RC=$?; say "full scan exit code $RC in $(( $(date +%s) - T0 )) s (1 expected)"
grep -o 'user=[^ ]*' "$OUT/scan-1-rare.log" | sed 's/user=//' | sort > "$OUT/scan-found.txt"
( cat "$OUT/rare-users.txt"; for i in 1 2 3 4 5; do echo "$STRAY-$i"; done ) | sort > "$OUT/injected.txt"
say "found exactly the injected rows: $(diff -q "$OUT/injected.txt" "$OUT/scan-found.txt" > /dev/null && echo YES || echo NO) (injected $(wc -l < "$OUT/injected.txt" | tr -d ' '), logged $(wc -l < "$OUT/scan-found.txt" | tr -d ' '))"

say "5. cleanup"; repair reconcile-2
cql "DELETE FROM discount.entitlements WHERE user_id IN ($STRAYS)"
T0=$(date +%s)
if scan scan-2-final; then say "final PASS in $(( $(date +%s) - T0 )) s"; else say "final scan FAILED"; fi
kill -TERM "$SAMPLER" 2>/dev/null || true   # it may have reached --parity.sample.duration already
wait "$SAMPLER" 2>/dev/null || true; trap - EXIT
grep -o 'RESULT parity-sample.*' "$OUT/sample.log" | tee -a "$OUT/drill.txt"
say "done"
