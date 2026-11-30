# Handoff

**Status (2026-11-30 22:30 IST):** Initiative 1 is done. Initiative 2, Phases 1-5 are done. **In progress: the
open-issue sweep** the user asked for ("address all the open issues"; scope chosen: fix every bug or gap in what is
already built, record an owner or a reason for the rest). The triage table is at the top of the HANDBOOK section
"Open-issue sweep" (before the Glossary). Phase 6 still waits for the user's "go". The user will paste a GitHub
repository URL for row 12 (CI): then add the remote, push main, read the Actions run with `gh`.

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

**Sweep progress (2026-11-30 23:10 IST):** done and committed: #16 (counters), #41 (strategy gauge), #19 (tier
thresholds in migration-core `RepeatTiers`), #21 (seed replace truncates), #7 (`ProcessedEventsJanitor`, V10, topic
retention), #44 + #53 (`config_audit`, V11 triggers), #48 (running-experiment freeze, V11), #1 (in-flight reservations), #2 #3 #5 (`RedisBudgetGuard`), #4 (`BudgetReconciler`), #46 (batched load). #57 #58 (shadow peek + lag recheck), #50 (variant guardrails), #56 (circuit breaker). Next (was: the Redis budget
group #1-#5 + #46 (design: track in-flight reservations in Redis so a reload subtracts them; detect a Redis restart by
`run_id`; check `maxmemory-policy`; a drift reconciler; poll `campaigns` for edits; batch `load.lua`, all DONE), then #57, #58,
#50, #56, #52, #8, #9, #17, #35, #36, #42, #24, #26, #33, #32, #6, #14, #11, #49. Flyway is at V11 (local DB at V9:
the next discount-service start applies V10 and V11). The janitor/guard/audit decisions and errors are in the sweep
section; it still needs its final write-up.

**Next action:** continue the sweep in the triage order (one fix, its test, one commit each; mark each row in the
open-issues table as resolved, with the commit). When done: finish the sweep section, run the full suite, stop and
report. Only after the user's "go": read Initiative 2 Phase 6 in `docs/PLAN.md`, add `## Initiative 2, Phase 6` with a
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
