#!/usr/bin/env bash
# Initiative 2, Phase 7: Dragonfly as a replica of the live Redis, key counts and contents compared, and memory per
# million keys on each. On the Compose stack (`docker compose -f infra/docker-compose.yml --profile dragonfly up -d
# redis dragonfly`). SYNTHETIC data: N cache entries in the service's key and value shape (infra/dragonfly/kv.py).
#   infra/dragonfly/replica_drill.sh <run-name> [keys=1000000]
# Steps: 1. both servers empty (refuses otherwise: it flushes them at the end)  2. load N keys into Redis
#        3. Dragonfly REPLICAOF redis: time to a stable sync  4. writes during replication reach the replica
#        5. compare every key (type, value, TTL)  6. memory: Redis, the replica, then Dragonfly loaded directly
#        7. leave both empty, Dragonfly a master again
# Output: infra/dragonfly/results/<run-name>/drill.txt (git-ignored).
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
RUN="$1"; N="${2:-1000000}"; OUT="$REPO/infra/dragonfly/results/$RUN"; mkdir -p "$OUT"
KV=(python3 "$REPO/infra/dragonfly/kv.py")
REDIS=127.0.0.1:6379; DF=127.0.0.1:6380
say() { echo "DRILL $(date '+%H:%M:%S') $*" | tee -a "$OUT/drill.txt"; }
r() { docker exec infra-redis-1 redis-cli "$@"; }
d() { docker exec infra-dragonfly-1 redis-cli "$@"; }
mem() { local line; line=$("${KV[@]}" mem "$2"); say "$1 $line" >&2; echo "$line" | sed -E 's/.* used_memory=([0-9]+).*/\1/'; }
per_million() { python3 -c "print(f'{($2 - $1) / $3 * 1_000_000 / 1048576:.1f}')"; }

say "code $(git -C "$REPO" rev-parse --short HEAD) keys=$N; redis $(r INFO server | tr -d '\r' | grep '^redis_version'); dragonfly $(d INFO server | tr -d '\r' | grep '^dragonfly_version'); host $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) cores"
[[ "$(r DBSIZE)" == 0 && "$(d DBSIZE)" == 0 ]] || { say "refusing: redis or dragonfly is not empty (this drill flushes both)"; exit 1; }
d REPLICAOF NO ONE > /dev/null

redis_base=$(mem "redis-empty" $REDIS)
"${KV[@]}" load $REDIS "$N" 1 3600 | tee -a "$OUT/drill.txt"
redis_full=$(mem "redis-loaded" $REDIS)
say "RESULT redis MiB per million keys: $(per_million "$redis_base" "$redis_full" "$N") (used_memory delta)"

df_base=$(mem "dragonfly-empty" $DF)
say "REPLICAOF redis 6379: $(d REPLICAOF redis 6379)"
"${KV[@]}" wait-sync $DF 600 | tee -a "$OUT/drill.txt"
say "$(docker logs infra-dragonfly-1 2>&1 | grep -E 'full sync|stable sync|AUX' | tail -3 | tr '\n' ' ')"

# Writes while replicating: new keys, overwrites, deletes, a TTL change.
"${KV[@]}" load $REDIS 1000 "$((N + 1))" 3600 > /dev/null
r DEL ent:v1:usr-0000001 ent:v1:usr-0000002 > /dev/null; r SET ent:v1:usr-0000003 overwritten KEEPTTL > /dev/null; r EXPIRE ent:v1:usr-0000004 120 > /dev/null
sleep 1
say "after live writes: redis dbsize=$(r DBSIZE) dragonfly dbsize=$(d DBSIZE); usr-0000003 on dragonfly=$(d GET ent:v1:usr-0000003) ttl usr-0000004=$(d TTL ent:v1:usr-0000004)"
"${KV[@]}" compare $REDIS $DF 'ent:*' | tee -a "$OUT/drill.txt"
df_repl=$(mem "dragonfly-replica" $DF)
say "RESULT dragonfly (replica) MiB per million keys: $(per_million "$df_base" "$df_repl" "$((N + 1000 - 2))")"

# Dragonfly loaded directly (not through replication), for the like-for-like number.
d REPLICAOF NO ONE > /dev/null; d FLUSHALL > /dev/null; sleep 1
df_base2=$(mem "dragonfly-empty-again" $DF)
"${KV[@]}" load $DF "$N" 1 3600 | tee -a "$OUT/drill.txt"
df_direct=$(mem "dragonfly-loaded" $DF)
say "RESULT dragonfly (direct) MiB per million keys: $(per_million "$df_base2" "$df_direct" "$N")"

r FLUSHALL > /dev/null; d FLUSHALL > /dev/null
say "done: both flushed, dragonfly role $(d ROLE | head -1)"
