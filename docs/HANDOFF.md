# Handoff

**Status (2026-11-30 17:30 IST):** Initiative 1 is done. Initiative 2, Phases 1-3 are done. **Waiting for the user's
"go" before Phase 4** ("Dual-write layer"). Do not start it without that.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. The order is Initiative 1 (done), then 2 (in progress), then 3a, then 4. Ask before
the stretch modules 3b and 3c.

**Where things live.** Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md`; the
Initiative 2 sections come after the "Initiative 1 completion audit", before the Glossary. Raw data: `docs/data/`
(`i2-phase-<n>-...`). Initiative 1 study book and interview guide: `docs/initiative-1-notes/`,
`docs/initiative-1-interview-guide/`.

**State.**
- `migration-toolkit` commands:
  - `seed`: the PostgreSQL population.
  - `scylla-migrate`: CQL migrations V1 (entitlements) and V2 (backfill_checkpoint).
  - `bench-load`, `bench`: the Phase 2 benchmark.
  - `backfill`, `backfill-verify`: Phase 3.
- Final `mvn -B clean verify` at 06b2855 (2026-11-30 17:24 IST):
  - discount-service: 175 unit + 90 integration tests, 94.62% / 81.82% coverage;
  - migration-toolkit: 33 + 36, 93.77% / 94.42% (floor 93% / 93%);
  - 18 Python tests OK.
- Rules every writer of `discount.entitlements` must keep:
  - `USING TIMESTAMP = version`;
  - one version = one content;
  - `updated_at` through `ScyllaEntitlementStore.toCqlPrecision` (truncated to milliseconds);
  - never mix LWT and plain writes on one row.
- Inputs for Phase 4, in the HANDBOOK open issues:
  - the upsert shares a PostgreSQL transaction with `processed_events`;
  - the ScyllaDB upsert cannot report whether it won;
  - the tier thresholds are duplicated in `seed/Tiers`;
  - `toCqlPrecision` must be used by the dual-write path.
- Local stack:
  - running: postgres (normal settings; 5,000,000 `usr-*` + 599,962 `lt-*` rows, fingerprint
    -14276566443153659505031), redis, kafka, prometheus, grafana, scylla (cores 5-6).
  - ScyllaDB `discount.entitlements` holds the full backfill from drill-2 (5,599,962 rows, verified EQUAL).
    `backfill_checkpoint` holds the drill jobs.
  - cassandra is stopped; its volume holds the benchmark data.
- Never `down -v` without asking. The user's uncommitted `.vscode/settings.json` change is theirs.

**Next action:** wait for "go". Then read Initiative 2 Phase 4 in `docs/PLAN.md`, add `## Initiative 2, Phase 4` with a
`> WORK IN PROGRESS` marker to the HANDBOOK, and follow the loop: announce, build, test, commit. Watch the 16 GB of RAM:
run only the stores a step needs.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
# experiments (from migration-toolkit/): mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=<Name> -Djacoco.skip=true
```
