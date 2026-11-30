# Handoff

**Status (2026-11-30 18:50 IST):** Initiative 1 is done. Initiative 2, Phases 1-4 are done. **Waiting for the user's
"go" before Phase 5** ("Parity checker"). Do not start it without that.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. The order is Initiative 1 (done), then 2 (in progress), then 3a, then 4. Ask before
the stretch modules 3b and 3c.

**Where things live.** Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md`; the
Initiative 2 sections come after the "Initiative 1 completion audit", before the Glossary. Raw data: `docs/data/`
(`i2-phase-<n>-...`). Initiative 1 study book and interview guide: `docs/initiative-1-notes/`,
`docs/initiative-1-interview-guide/`.

**State.**
- Modules:
  - `migration-core` (library): `EntitlementRow`, `RowComparison`, `ScyllaEntitlementStore`, CQL migrations V1/V2,
    the `TestScylla` test-jar.
  - `discount-service`: the dual-write layer in `dualwrite/`, Flyway V8.
  - `migration-toolkit`: `seed`, `scylla-migrate`, `bench*`, `backfill*`, `reconcile`.
- Final `mvn -B clean verify` at 578416a, in a clean git worktree (2026-11-30 18:45 IST):
  - migration-core: 6 unit + 12 integration tests;
  - discount-service: 177 + 97, 93.68% / 81.47% coverage;
  - migration-toolkit: 29 + 26, 93.70% / 94.56%;
  - 18 Python tests OK.
- **Build outside VS Code's reach.** The editor's Java extension compiles into the same `target/classes`. Until its
  project is refreshed it writes broken classes ("Unresolved compilation problems") that Maven then tests or packages.
  - For drills and the final verification: `git worktree add --detach <scratchpad>/wt HEAD`, build and run there,
    then `git worktree remove`.
  - Check with `command grep -rla 'Unresolved compilation' */target/classes`. The shell's `grep` is a wrapper that
    skips binary files without `-a`.
- Local stack:
  - postgres: 5,599,962 entitlements; strategy `OLD_ONLY`; outbox empty.
  - ScyllaDB `discount.entitlements` equal to PostgreSQL (verified by a full reconcile).
  - redis, kafka, prometheus, grafana: running. cassandra: stopped.
- Inputs for Phase 5, in the HANDBOOK open issues:
  - the sweep is PostgreSQL-driven (rows only in ScyllaDB are invisible) and runs on demand;
  - the toolkit has no metrics endpoint yet (parity must expose a mismatch rate to Prometheus);
  - the backfill metrics are still to do.
- Never `down -v` without asking. The user's uncommitted `.vscode/settings.json` change is theirs.

**Next action:** wait for "go". Then read Initiative 2 Phase 5 in `docs/PLAN.md`, add `## Initiative 2, Phase 5` with a
`> WORK IN PROGRESS` marker to the HANDBOOK, and follow the loop: announce, build, test, commit. Watch the 16 GB of RAM:
run only the stores a step needs.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
# experiments (from migration-toolkit/): mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=<Name> -Djacoco.skip=true
```
