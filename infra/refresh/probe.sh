#!/bin/bash
# Initiative 3a, Phase 1. probe.sh <name> <seconds>: point reads of entitlements at a fixed 1,000/s (pgbench, 4
# clients, inside the postgres container), then count, p50, p99, p99.9 and max latency in ms from pgbench's
# per-transaction log. With -R, pgbench measures latency from each read's SCHEDULED start, so queueing counts.
# Output: infra/refresh/results/ (git-ignored).
set -euo pipefail
name=$1; secs=$2; here=$(cd "$(dirname "$0")" && pwd); out=$here/results; mkdir -p "$out"
C=infra-postgres-1
docker cp "$here/probe.sql" $C:/tmp/probe.sql >/dev/null
# The database is pgbench's LAST, positional argument: -d means --debug (HANDBOOK, I3a Phase 1 log, item 5).
docker exec $C sh -c "rm -f /tmp/probe_$name*; cd /tmp && pgbench -n -h localhost -U discount -f /tmp/probe.sql -c 4 -j 2 -R 1000 -T $secs -l --log-prefix=probe_$name discount" > "$out/pgbench_$name.txt" 2>&1
docker exec $C sh -c "cat /tmp/probe_$name*" | awk '{print $3}' | sort -n > "$out/lat_$name.txt"
python3 - "$out/lat_$name.txt" "$name" <<'PY'
import sys
v=[int(x) for x in open(sys.argv[1])]
p=lambda q: v[min(len(v)-1,int(q*len(v)))]/1000
print("PROBE %s reads=%d p50_ms=%.3f p99_ms=%.3f p999_ms=%.3f max_ms=%.3f" % (sys.argv[2],len(v),p(.5),p(.99),p(.999),v[-1]/1000))
PY
