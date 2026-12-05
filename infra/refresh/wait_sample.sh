#!/bin/bash
# Initiative 3a, Phase 3. wait_sample.sh <seconds> <out-file>: every 200 ms, what PostgreSQL's client backends of the
# discount database are doing (pg_stat_activity: active and waiting on what), plus the postgres container's CPU every
# 2 s. Prints the share of samples per (state, wait event): where the time of the running workers goes.
set -uo pipefail
secs=$1; out=$2
end=$(( $(date +%s) + secs ))
: > "$out"
( while [ "$(date +%s)" -lt "$end" ]; do docker stats --no-stream --format '{{.CPUPerc}}' infra-postgres-1 >> "$out.cpu"; sleep 2; done ) &
cpu=$!
while [ "$(date +%s)" -lt "$end" ]; do
  docker exec -i infra-postgres-1 psql -U discount -d discount -At -F '|' -c "SELECT replace(state, ' ', '_'), coalesce(wait_event_type, 'CPU'), coalesce(wait_event, '-') FROM pg_stat_activity WHERE datname = 'discount' AND backend_type = 'client backend' AND pid <> pg_backend_pid() AND state <> 'idle'" >> "$out"
  sleep 0.2
done
wait $cpu
echo "samples of active backends: $(wc -l < "$out")"
sort "$out" | uniq -c | sort -rn | awk -v n="$(wc -l < "$out")" '{printf "  %5.1f%%  %s\n", 100*$1/n, $2}' | head -15
echo "postgres container CPU (docker stats, every 2 s): $(sort -n "$out.cpu" | tr '\n' ' ')"
