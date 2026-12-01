# Handoff

**Status (2026-12-01):** Initiative 1 is done. Initiative 2, Phases 1-5 are done. The open-issue sweep the user asked
for after Phase 5 is done (HANDBOOK section "Open-issue sweep", before the Glossary). **Waiting for two things from the
user:** (1) "go" before Initiative 2, Phase 6 ("Read cutover controller"); (2) a GitHub repository URL for open issue
"CI has never run on GitHub" (then: `git remote add origin <url>`, push main, read the Actions run with `gh`). Do not
start Phase 6 without "go".

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Order: Initiative 1 (done), then 2 (in progress), then 3a, then 4. Ask before the
stretch modules 3b and 3c.

**Where things live.** Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (Start here with
the status table; Initiative 2 sections after the "Initiative 1 completion audit"; then "Open-issue sweep"; Glossary;
Open issues). Raw data: `docs/data/` (`i2-phase-<n>-...`, `sweep-...`). Initiative 1 study book and interview guide:
`docs/initiative-1-notes/`, `docs/initiative-1-interview-guide/`.

**State of the code** (last commit dd897d3; clean `mvn -B clean verify` at 70ee12d, 2026-11-30 23:42 IST, in a git
worktree: migration-core 10 + 12; discount-service 190 + 117, 93.85% lines / 82.40% branches; migration-toolkit 38 + 41,
94.72% / 93.64%; 18 Python tests OK; promtool rule tests SUCCESS).
- `migration-core` (library): `EntitlementRow`, `RowComparison` (5 classes incl. `MISSING_IN_OLD`), `RepeatTiers` (the
  one copy of the tier thresholds), `ScyllaEntitlementStore`, CQL migrations V1/V2, the `TestScylla` test-jar.
- `discount-service`: Flyway V1-V11 (V9 hash index for the parity sampler; V10 `processed_events` age index; V11
  `config_audit` triggers + running-experiment freeze). Flyway's PostgreSQL transactional lock is OFF (it deadlocks
  `CREATE INDEX CONCURRENTLY`). Sweep additions: `RedisBudgetGuard` (only with `budget.ledger=redis`),
  `BudgetReconciler`, in-flight Redis reservations, `ProcessedEventsJanitor`, `CircuitBreaker` (order service),
  `EntitlementReader.peek` (shadow), shadow `cause=lag` recheck, `experiment.evaluate{experiment,variant,outcome}`.
- `migration-toolkit`: `seed`, `scylla-migrate`, `bench*` (refuses the migration keyspace; default `bench`),
  `backfill*`, `reconcile` (re-reads repairs), `parity-scan`, `parity-sample`; `/metrics` on 9464 while a long command
  runs. `CqlWritersTest` pins down who may write ScyllaDB's entitlements table.
- infra: Compose (Kafka now 3.9.1), Prometheus job `migration-toolkit` + `rules.yml`/`rules_test.yml`, Grafana
  dashboards `discount-load` and `migration-parity`, `infra/parity/parity_drill.sh`, `infra/kafka/dlt_replay.sh`.
- CI (`.github/workflows/ci.yml`): build + all tests + coverage floors, Python tests, promtool, image. Never run on
  GitHub (no remote yet).

**Build outside VS Code's reach.** The editor's Java extension compiles into the same `target/classes` and has written
broken classes there before.
- Tests during work: copy the tree to the scratchpad (`rsync -a --delete --exclude target --exclude .git`) and run
  Maven there (a helper `mvnx.sh` lived in the old scratchpad; recreate it if needed).
- Drills and final verification: `git worktree add --detach <scratchpad>/wt HEAD`, build there, then remove it.
- Check with `command grep -rla 'Unresolved compilation' */target/classes` (the shell's `grep` skips binaries without `-a`).
- A partial build now reports only its own coverage (stale JaCoCo data is deleted); add `-Djacoco.skip=true` to it.
- Adding a second constructor to a `@ConfigurationProperties` record needs `@ConstructorBinding` (bitten twice).

**Local stack** (Docker Compose `infra/docker-compose.yml`):
- postgres: 5,599,962 SYNTHETIC entitlements, Flyway at V9 (the next discount-service start applies V10 and V11);
  strategy `OLD_ONLY`; outbox empty.
- ScyllaDB `discount.entitlements` equal to PostgreSQL (`parity-scan` PASS at 2026-11-30 23:27 after the last
  measurement). Tombstones exist for `drill-stray-1..5` and `drill-drill-3-stray-1..5`: never reuse those IDs.
- Kafka container still runs 3.8.1 (Compose says 3.9.1; recreating it drops its topics, so it was left to the user).
  `orders.placed` holds one SYNTHETIC malformed record from the DLT replay check; it will dead-letter at the next start.
- redis, prometheus, grafana running; cassandra stopped. Never `down -v` without asking. The user's uncommitted
  `.vscode/settings.json` change is theirs: do not commit it.

**Inputs for Phase 6** (open issues owned by it): enforce "a recent `parity-scan` PASS" before each cutover step (today
only an exit code); guard `NEW_ONLY` until reads are cut over; shadow reads should compare with
`ParityComparer`/`RowComparison` so "different" means the same everywhere.

**Next action:** wait for "go" (or the repository URL). On "go": read Initiative 2, Phase 6 in `docs/PLAN.md`, add
`## Initiative 2, Phase 6` with a `> WORK IN PROGRESS` marker to the HANDBOOK (after the sweep section), and follow the
loop: announce, build, test, commit. Watch the 16 GB of RAM: run only the stores a step needs.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it; never pipe mvn into head
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
# one test or experiment: mvn -B -pl <module> -am verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false \
#   -Dfailsafe.failIfNoSpecifiedTests=false -Dit.test=<Name> -Djacoco.skip=true
```
