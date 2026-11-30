# Handoff

**Status (2026-11-30 23:45 IST):** Initiative 1 is done. Initiative 2, Phases 1-5 are done. The open-issue sweep the
user asked for is done (HANDBOOK section "Open-issue sweep", before the Glossary). **Waiting for the user's "go" before
Phase 6** ("Read cutover controller"), and for a GitHub repository URL for row 12 (CI): then add the remote, push
main, read the Actions run with `gh`.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. The order is Initiative 1 (done), then 2 (in progress), then 3a, then 4. Ask before
the stretch modules 3b and 3c.

**Where things live.** Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md`; the
Initiative 2 sections come after the "Initiative 1 completion audit", before the Glossary. Raw data: `docs/data/`
(`i2-phase-<n>-...`). Initiative 1 study book and interview guide: `docs/initiative-1-notes/`,
`docs/initiative-1-interview-guide/`.

**State.**
- Modules:
  - `migration-core` (library): `EntitlementRow`, `RowComparison` (5 classes incl. `MISSING_IN_OLD`),
    `ScyllaEntitlementStore`, CQL migrations V1/V2, the `TestScylla` test-jar.
  - `discount-service`: the dual-write layer in `dualwrite/`; Flyway V8, and V9 (hash index for the parity sampler,
    `CREATE INDEX CONCURRENTLY`; Flyway's `postgresql.transactional-lock` is off because it deadlocks that).
  - `migration-toolkit`: `seed`, `scylla-migrate`, `bench*`, `backfill*`, `reconcile`, `parity-scan`,
    `parity-sample`; `/metrics` on 9464 (`MetricsEndpoint`) while a long command runs.
- infra: Prometheus job `migration-toolkit` (host.docker.internal:9464/9465), `prometheus/rules.yml` + `rules_test.yml`
  (promtool, also in CI), Grafana dashboard "Migration parity", `infra/parity/parity_drill.sh`.
- Final `mvn -B clean verify` at d1d97fd in a clean worktree (2026-11-30 22:04 IST): migration-core 8 + 12; discount-service 177 + 97, 93.68% / 81.47%; migration-toolkit 37 + 39, 94.61% / 93.52%; 18 Python tests OK; promtool SUCCESS.
- **Build outside VS Code's reach.** The editor's Java extension compiles into the same `target/classes`.
  - Tests during a phase: copy the tree to the scratchpad (`rsync --exclude target --exclude .git`) and run Maven there.
  - Drills and the final verification: `git worktree add --detach <scratchpad>/wt HEAD`, build there, then remove it.
  - Check jars with `command grep -rla 'Unresolved compilation'` (the shell's `grep` skips binaries without `-a`).
- Local stack:
  - postgres: 5,599,962 entitlements; V9 applied; strategy `OLD_ONLY`; outbox empty.
  - ScyllaDB `discount.entitlements` equal to PostgreSQL (final `parity-scan` PASS after drill-3, 21:36).
  - ScyllaDB holds tombstones for `drill-stray-1..5` and `drill-drill-3-stray-1..5` (plain DELETEs): never reuse those IDs.
  - redis, kafka, prometheus (recreated with rules.yml), grafana: running. cassandra: stopped.
- Inputs for Phase 6, in the HANDBOOK open issues:
  - enforce "a recent `parity-scan` PASS" before each cutover step (today only an exit code);
  - guard `NEW_ONLY` until reads are cut over (Phase 4 issue);
  - shadow reads compare with `ParityComparer`/`RowComparison` so "different" means the same everywhere;
  - the PostgreSQL side of the sampler over-counted in two drills (cause [UNVERIFIED]).
- Never `down -v` without asking. The user's uncommitted `.vscode/settings.json` change is theirs.

**Sweep result.** 31 of 58 rows resolved (commits listed in the HANDBOOK's "Resolved in the sweep" table); the
open-issues table now holds 28 rows, each with an owner phase or a reason. Flyway is at V11; the local database is at
V9 (the next discount-service start applies V10 and V11). Local Kafka still runs 3.8.1; Compose now says 3.9.1 (applies
at the next `up`, which drops the broker's topics). Final clean verify at 70ee12d: migration-core 10 + 12; discount-
service 190 + 117, 93.85% / 82.40%; migration-toolkit 38 + 41, 94.72% / 93.64%; 18 Python OK; promtool SUCCESS.

**Next action:** wait for "go". Then read Initiative 2 Phase 6 in `docs/PLAN.md`, add `## Initiative 2, Phase 6` with a
`> WORK IN PROGRESS` marker to the HANDBOOK, and follow the loop: announce, build, test, commit. Watch the 16 GB of RAM:
run only the stores a step needs.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
# experiments (from migration-toolkit/): mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=<Name> -Djacoco.skip=true
```
