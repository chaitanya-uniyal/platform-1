#!/bin/bash
# Initiative 3a, Phase 6. slow_store.sh <delay-s> <duration-s> <cpus>: after <delay-s>, limit the postgres container to
# <cpus> CPUs for <duration-s> (a degraded store: a noisy neighbour, a smaller instance), then give it back all 10 CPUs
# of the Docker VM. Restores on any exit. Note: `docker update --cpus 0` does NOT remove a limit (HANDBOOK, I3a Phase 6
# log), so the restore sets 10, the whole VM. Prints the container clock at each change (the probe's clock).
set -uo pipefail
C=infra-postgres-1
delay=$1; duration=$2; cpus=$3
restore() { docker update --cpus 10 $C >/dev/null && echo "SLOW_STORE restored 10 CPUs at $(docker exec $C date +%s.%N)"; }
trap restore EXIT
sleep "$delay"
docker update --cpus "$cpus" $C >/dev/null && echo "SLOW_STORE limited to $cpus CPUs at $(docker exec $C date +%s.%N)"
sleep "$duration"
