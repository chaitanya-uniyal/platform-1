# Handoff

**Status:** Initiative 1, Phases 1-5 done; 71 unit + 60 integration tests passing (`mvn -B verify`, 2026-11-24 00:17 IST); Phase 6 waits for the user's "go".

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Initiative 1 (discount service), then 2 (datastore/cache migration), 3a (refresh pipeline), 4 (reliability lab).

**Where things live.**
- Scope: `docs/PLAN.md`.
- Everything learned and built: `docs/HANDBOOK.md` (start with "Start here").
- Working rules: `CLAUDE.md`.
- Raw experiment data: `docs/data/`.
- Code: `discount-service/`, local stack in `infra/docker-compose.yml`.

**Next action (only after the user says "go"): Initiative 1, Phase 6 "Experimentation"** (PLAN.md, Phase 6):
- Deterministic bucketing: `hash(userId + experimentId) mod 100` with Murmur3.
- Deduplicated exposure logging into the existing `experiments` / `exposure_log` tables (V1).
- A synthetic users/orders simulator with a different conversion rate per variant.
- An analysis script (two-proportion z-test + sample-ratio-mismatch check).
- Wire the experiment and variant into the `experiment` field of the evaluate response (`api/EvaluateResponse.ExperimentInfo`, currently always null).
- Expected new package: `discount-service/src/main/java/com/platform1/discount/experiment/`.
- Start a "Initiative 1, Phase 6" section in `docs/HANDBOOK.md` with the `> WORK IN PROGRESS` marker.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify
docker compose -f infra/docker-compose.yml up -d
$JAVA_HOME/bin/java -jar discount-service/target/discount-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
```

**Open issues** (details in HANDBOOK "Open issues and technical debt"):
- The Redis budget ledger can overspend if a reload happens during in-flight reservations (not the default).
- No reconciliation job and no campaign admin API.
- `processed_events` has no retention, and there is no DLT replay tool.
- Kafka image pinned to 3.8.1.
- No CI or Dockerfile yet.
- k6 not installed (needed in Phase 8: `brew install k6`).
