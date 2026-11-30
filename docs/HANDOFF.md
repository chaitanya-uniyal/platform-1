# Handoff

**Status (2026-11-30 16:40 IST):** Initiative 1 is done. Initiative 2, Phases 1 and 2 are done. **Waiting for the
user's "go" before Phase 3** ("Migration tool (backfill)"). Do not start it without that.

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
  - `scylla-migrate`: the CQL migrations, `cql/V1__entitlements.cql`.
  - `bench-load`, `bench`: the proof-of-concept benchmark, driven by `infra/bench/poc.sh` and
    `infra/bench/bench.override.yml`.
- `ScyllaEntitlementStore`: every write is `USING TIMESTAMP = version`, and the session default is `LOCAL_QUORUM`.
- Final `mvn -B clean verify` at 60f0ea6 (2026-11-30 16:37 IST):
  - discount-service: 175 unit + 90 integration tests, 94.62% / 81.82% coverage;
  - migration-toolkit: 28 + 27, 94.02% / 94.20% (floor 93% / 93%);
  - 18 Python tests OK.
- Inputs for Phase 3 (all in the HANDBOOK open issues):
  - page with the database's ordering; the collation is en_US.utf8;
  - the backfill must write `USING TIMESTAMP = version`; that is what makes backfill and dual write commute;
  - keep `gc_grace_seconds` longer than the backfill window if deletes are ever added.
- Inputs for Phase 4:
  - the upsert shares a PostgreSQL transaction with `processed_events`;
  - the ScyllaDB upsert cannot report whether it won;
  - the tier thresholds are duplicated in `seed/Tiers`.
- Local stack: postgres (normal settings, no memory limit; 5,000,000 `usr-*` rows restored, fingerprint
  -14276566443153659505031), redis, kafka, prometheus and grafana are running. The scylla and cassandra containers
  are stopped:
  - their volumes hold the benchmark data (`discount.entitlements`, 5,000,000 rows, plus poc writes with huge
    versions);
  - before Phase 3, TRUNCATE `discount.entitlements` in ScyllaDB (or recreate the volume, after asking).
  - The scylla service in the base Compose file uses cores 5-6; the benchmark override uses 1-2.
- Never `down -v` without asking. The user's uncommitted `.vscode/settings.json` change is theirs.

**Next action:** wait for "go". Then read Initiative 2 Phase 3 in `docs/PLAN.md`, add `## Initiative 2, Phase 3` with a
`> WORK IN PROGRESS` marker to the HANDBOOK, and follow the loop: announce, build, test, commit. Watch the 16 GB of RAM:
run only the stores a step needs.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
# experiments (from migration-toolkit/): mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=<Name> -Djacoco.skip=true
```
