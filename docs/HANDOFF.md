# Handoff

**Status (2026-11-24, after commit c9c8ca8):** Initiative 1, Phases 1-6 done. **Phase 7 "Rollout machinery" is in
progress: steps 1-5 are built, tested and committed; steps 6 (adversarial review) and 7 (docs, full suite, stop) remain.**
Last full `mvn -B verify` was at the end of Phase 6 (129 unit + 75 integration). Since then only targeted Phase 7 tests
have been run (all passing); the full suite has NOT been run on Phase 7 code yet.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Initiative 1 (discount service), then 2, 3a, 4.

**Where things live.**
- Scope: `docs/PLAN.md`. Working rules: `CLAUDE.md`.
- Everything learned and built: `docs/HANDBOOK.md`. The Phase 7 section is a `> WORK IN PROGRESS` block with every
  note, error and measurement so far (read it first).
- Raw data: `docs/data/` (Phase 7: `phase-7-rollout-rehearsal-2026-11-24.csv`).

**Phase 7 as built (commits ecfba08, 8b78d84, 1b28a4a, c9c8ca8):**
- `rollout/`: `feature_flags` table (V6, seeded `precomputed-read-path` at 100%), `FeatureFlags` (Caffeine
  refreshAfterWrite 5 s, keeps last known flags on a failed refresh, per-flag fallback), `FlagState.includes` (Murmur3
  `bucket(userId, flagKey) < rollout_pct`), `ReadPathRouter` (PRECOMPUTED / LEGACY / LEGACY_WITH_SHADOW),
  `ShadowComparator` (bounded pool, `discount.shadow.mismatch{reason}` = `discount_shadow_mismatch_total`, comparisons,
  errors, skipped; MDC copied; logs ≤10/s), `RolloutProperties`.
- `legacy/`: `SimulatedOrderService` (JDK HttpServer, own port, latency/jitter/failure rate, started by the local profile
  on 8090 or by `TestcontainersConfig` on a random port), `OrderServiceClient` (RestClient on JDK HttpClient, 200 ms
  connect / 500 ms read, no retries, `legacy.order.service{outcome}`), `LegacyEntitlementReader` (legacy definition:
  every order counts, unlike ADR 0001), `LegacyLookupException` → 503 in `ApiExceptionHandler`.
- `api/EvaluationService`: routes the entitlement source per user; pure shared `price(...)`; `discount.evaluate{path}`.
- Tests: `FlagStateTest`, `FeatureFlagsTest`, `FeatureFlagsIT`, `OrderServiceClientTest`, `LegacyEntitlementReaderTest`,
  `ShadowComparatorTest`, `api/ReadPathRolloutIT`, a Prometheus-name test in `DiscountControllerTest`; helper
  `rollout/Flags` (tests must `reset()` flags in teardown).
- Experiment: `rollout/RolloutRehearsalExperiment` (results in the WIP block).

**Next actions, in order:**
1. Run `mvn -B verify` (log to a file, grep it) and the Python tests. Fix anything that fails and record it in the WIP block.
2. Step 6: adversarial review with a Workflow (as in Phase 6: 3 reviewers on code/concurrency, rollout/shadow
   validity and experiment methodology, and production readiness + doc honesty; then 1 skeptic; read-only, no Maven).
   Fix the confirmed findings with tests and record all of them.
3. Step 7: replace the WIP block with the full Phase 7 section (fixed subheadings; decisions table must include: no new
   dependency (JDK HttpServer and RestClient), V6 seeded at 100% and why, fallback = the current path, no retries on the
   legacy call, shadow only for legacy-served users, async bounded shadow, flag key as salt, legacy definition differs on
   purpose; "differs from production": no admin API/audit for flags, no reverse shadow during canary, no automatic
   canary analysis or auto-rollback, per-instance convergence ≤ refresh-after, the shadow compares only successful legacy
   answers, simulated dependency, client-side latency on loopback). Update "Start here" (architecture, status table,
   a local rollout demo that has actually been run), the Glossary (feature flag, kill switch, canary, shadow traffic,
   read timeout) and Open issues. Run the full suite, commit, overwrite this file, and STOP with a 3-5 line report.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify
python3 -m unittest discover -s discount-service/analysis -v
docker compose -f infra/docker-compose.yml up -d
$JAVA_HOME/bin/java -jar discount-service/target/discount-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
```

**Open issues** (details in HANDBOOK "Open issues and technical debt"):
- Redis budget ledger reload window (not the default); no reconciliation job; no campaign/experiment/flag admin API.
- One RUNNING experiment; untriggered exposures; no per-variant guardrails.
- `processed_events` retention, no DLT replay tool, Kafka pinned to 3.8.1.
- No CI or Dockerfile; Python tests not in `mvn verify`; k6 not installed (Phase 8: `brew install k6`).
