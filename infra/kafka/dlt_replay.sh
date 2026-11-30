#!/usr/bin/env bash
# Replays dead-lettered order events (orders.placed.dlt) into orders.placed, on the local stack (Phase 4 open issue: no
# DLT replay tool). Safe to replay: the consumer is idempotent (processed_events + the version guard), so an event that
# was already applied changes nothing, and a poison pill simply dead-letters again.
#   infra/kafka/dlt_replay.sh --dry-run [--match <regex>]   # list what WOULD be replayed; changes nothing
#   infra/kafka/dlt_replay.sh [--match <regex>]             # replay; each DLT record is offered ONCE (consumer group)
# --match filters on the raw "key<TAB>value" line (e.g. an eventId or a userId). In a real run, records that do not
# match are consumed too (the group moves past them) and are written to the skipped file, so run --dry-run with the
# same filter first. Output: infra/kafka/results/<timestamp>/ (git-ignored). Needs the Compose kafka container.
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
DRY=0; MATCH=""
while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY=1 ;;
    --match) MATCH="$2"; shift ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done
OUT="$REPO/infra/kafka/results/$(date '+%Y%m%d-%H%M%S')"; mkdir -p "$OUT"
KAFKA=(docker exec -i infra-kafka-1); BIN=/opt/kafka/bin
SEP=$'\t'
# A dry run reads with a throwaway group (it commits nothing the real replay uses); a real run uses "dlt-replay".
GROUP="dlt-replay"; [ "$DRY" = 1 ] && GROUP="dlt-replay-dry-$$"
"${KAFKA[@]}" "$BIN/kafka-console-consumer.sh" --bootstrap-server localhost:9092 --topic orders.placed.dlt --group "$GROUP" \
  --from-beginning --timeout-ms 10000 --property print.key=true --property "key.separator=$SEP" \
  > "$OUT/dlt.txt" 2> "$OUT/consumer.log" || true      # exits non-zero on the idle timeout: that is the normal end
if [ -n "$MATCH" ]; then
  grep -E -- "$MATCH" "$OUT/dlt.txt" > "$OUT/replay.txt" || true
  grep -v -E -- "$MATCH" "$OUT/dlt.txt" > "$OUT/skipped.txt" || true
else
  cp "$OUT/dlt.txt" "$OUT/replay.txt"; : > "$OUT/skipped.txt"
fi
read_n=$(wc -l < "$OUT/dlt.txt" | tr -d ' '); replay_n=$(wc -l < "$OUT/replay.txt" | tr -d ' ')
if [ "$DRY" = 1 ]; then
  echo "DRY RUN: $read_n records in orders.placed.dlt not yet replayed by group dlt-replay would be read; $replay_n match" \
    | tee "$OUT/summary.txt"
  head -5 "$OUT/replay.txt"
  exit 0
fi
if [ "$replay_n" -gt 0 ]; then
  "${KAFKA[@]}" "$BIN/kafka-console-producer.sh" --bootstrap-server localhost:9092 --topic orders.placed \
    --property parse.key=true --property "key.separator=$SEP" < "$OUT/replay.txt"
fi
echo "REPLAYED $replay_n of $read_n records to orders.placed (skipped: $OUT/skipped.txt)" | tee "$OUT/summary.txt"
