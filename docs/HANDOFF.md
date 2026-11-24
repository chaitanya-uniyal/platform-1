# Handoff

**Status:** Initiative 1, Phases 1-6 done. 129 unit + 75 integration tests pass (`mvn -B verify`, 2026-11-24 21:36 IST),
plus 18 Python analysis tests. Phase 7 waits for the user's "go".

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Initiative 1 (discount service), then 2 (datastore/cache migration), 3a (refresh pipeline), 4 (reliability lab).

**Where things live.**
- Scope: `docs/PLAN.md`.
- Everything learned and built: `docs/HANDBOOK.md` (start with "Start here"; Phase 6 is the latest section).
- Working rules: `CLAUDE.md`.
- Raw experiment data: `docs/data/`.
- Code: `discount-service/` (Java), `discount-service/analysis/` (Python A/B analysis), local stack in `infra/docker-compose.yml`.

**Next action (only after the user says "go"): Initiative 1, Phase 7 "Rollout machinery"** (PLAN.md, Phase 7):
- Feature flags in a config table, read with a short cache: a new Flyway migration (V6). The JVM-cache pattern is
  `cache/CachedRuleCatalog` / `experiment/ExperimentCatalog`.
- A percentage ramp that reuses the experiment bucketing (`experiment/Bucketing`). Reuse the ramp-stable idea: raising
  the percentage must never move a user out of the new path.
- A "legacy" implementation that calls a deliberately slow simulated order service.
- A shadow mode that runs both paths, serves the legacy answer and emits `discount_shadow_mismatch_total` when they disagree.
- Start an "Initiative 1, Phase 7" section in `docs/HANDBOOK.md` with the `> WORK IN PROGRESS` marker.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify
python3 -m unittest discover -s discount-service/analysis -v
docker compose -f infra/docker-compose.yml up -d
$JAVA_HOME/bin/java -jar discount-service/target/discount-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
```

**Open issues** (details in HANDBOOK "Open issues and technical debt"):
- The Redis budget ledger can overspend if a reload happens during in-flight reservations (not the default).
- No reconciliation job and no campaign/experiment admin API (experiments are started and stopped by SQL).
- One RUNNING experiment at a time; exposures are not "triggered"; no per-variant guardrail metrics.
- `processed_events` has no retention, and there is no DLT replay tool.
- Kafka image pinned to 3.8.1.
- No CI or Dockerfile yet; the Python tests are not part of `mvn verify`.
- k6 not installed (needed in Phase 8: `brew install k6`).
