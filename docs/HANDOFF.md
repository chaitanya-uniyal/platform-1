# Handoff

**Status (2026-12-01):** Initiative 1 is done. Initiative 2, Phases 1-6 are done (Phase 6: read cutover controller,
HANDBOOK section "Initiative 2, Phase 6"), plus the open-issue sweep. CI runs on GitHub (`origin` =
github.com/chaitanya-uniyal/platform-1; `gh` logged in) and is green. **Waiting for the user's "go"** before
Initiative 2, Phase 7 ("Cache replacement (Redis to Dragonfly)"). Do not start Phase 7 without "go".

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Order: Initiative 1 (done), then 2 (in progress), then 3a, then 4. Ask before the
stretch modules 3b and 3c.

**Where things live.** Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (Start here with
the status table; Initiative 2 sections after the "Initiative 1 completion audit"; then "Open-issue sweep"; Glossary;
Open issues). Raw data: `docs/data/` (`i2-phase-<n>-...`, `sweep-...`). Initiative 1 study book and interview guide:
`docs/initiative-1-notes/`, `docs/initiative-1-interview-guide/`.

**State of the code** (clean `mvn -B clean verify` at ac85694, 2026-12-01 22:41 IST, in a git worktree: migration-core
10 + 12; discount-service 201 + 126, 93.79% lines / 82.71% branches; migration-toolkit 38 + 42, 94.49% / 93.22%;
18 Python tests OK; promtool rule tests SUCCESS).
- `migration-core` (library): `EntitlementRow`, `RowComparison` (5 classes incl. `MISSING_IN_OLD`), `RepeatTiers` (the
  one copy of the tier thresholds), `ScyllaEntitlementStore`, CQL migrations V1/V2, the `TestScylla` test-jar.
- `discount-service`: Phase 6 `cutover/` (`ReadCutover` = the cache's `EntitlementSource`, routes per user above the
  cache; `StoreShadow`); Redis keys `ent:v1:<user>` (PostgreSQL) and `ent:scylla:v1:<user>` (ScyllaDB). Flyway V1-V12
  (V12: `parity_scan_runs`, flag `new-store-reads`, setting `parity-gate-max-age`, guard triggers; tests move the
  switches with `support/MigrationSteps`, raw UPDATEs are refused). Earlier: Flyway V1-V11 (V9 hash index for the parity sampler; V10 `processed_events` age index; V11
  `config_audit` triggers + running-experiment freeze). Flyway's PostgreSQL transactional lock is OFF (it deadlocks
  `CREATE INDEX CONCURRENTLY`). Sweep additions: `RedisBudgetGuard` (only with `budget.ledger=redis`),
  `BudgetReconciler`, in-flight Redis reservations, `ProcessedEventsJanitor`, `CircuitBreaker` (order service),
  `EntitlementReader.peek` (shadow), shadow `cause=lag` recheck, `experiment.evaluate{experiment,variant,outcome}`.
- `migration-toolkit`: `seed`, `scylla-migrate`, `bench*` (refuses the migration keyspace; default `bench`),
  `backfill*`, `reconcile` (re-reads repairs), `parity-scan` (records its verdict in `parity_scan_runs`), `parity-sample`; `/metrics` on 9464 while a long command
  runs. `CqlWritersTest` pins down who may write ScyllaDB's entitlements table.
- infra: Compose (Kafka now 3.9.1), Prometheus job `migration-toolkit` + `rules.yml`/`rules_test.yml`, Grafana
  dashboards `discount-load` and `migration-parity`, `infra/parity/parity_drill.sh`, `infra/kafka/dlt_replay.sh`.
- CI (`.github/workflows/ci.yml`): build + all tests + coverage floors, Python tests, promtool, image; `test-reports`
  artifact on failure. Green on GitHub. Read a run with `gh run view <id> --log-failed`; push `main` after each
  committed step and check the run.

**Build outside VS Code's reach.** The editor's Java extension compiles into the same `target/classes` and has written
broken classes there before.
- Tests during work: copy the tree to the scratchpad (`rsync -a --delete --exclude target --exclude .git`) and run
  Maven there (a helper `mvnx.sh` lived in the old scratchpad; recreate it if needed).
- Drills and final verification: `git worktree add --detach <scratchpad>/wt HEAD`, build there, then remove it.
- Check with `command grep -rla 'Unresolved compilation' */target/classes` (the shell's `grep` skips binaries without `-a`).
- A partial build now reports only its own coverage (stale JaCoCo data is deleted); add `-Djacoco.skip=true` to it.
- Adding a second constructor to a `@ConfigurationProperties` record needs `@ConstructorBinding` (bitten twice).

**Local stack** (Docker Compose `infra/docker-compose.yml`):
- postgres: 5,599,962 SYNTHETIC entitlements, Flyway at V12; strategy `OLD_ONLY`; `new-store-reads` 0%, shadow off;
  outbox empty; `parity_scan_runs` holds the drill's 5 PASS runs. Users usr-0000001..usr-0005000 carry the drill's
  versions 70,000,000+ (drill events `cutover-drill-1-*`): later drills need versions above that.
- ScyllaDB `discount.entitlements` equal to PostgreSQL (`parity-scan` PASS at 2026-12-01 22:34 IST, end of the
  Phase 6 drill). Tombstones exist for `drill-stray-1..5` and `drill-drill-3-stray-1..5`: never reuse those IDs.
- Kafka container still runs 3.8.1 (Compose says 3.9.1; recreating it drops its topics, so it was left to the user).
  `orders.placed` held one SYNTHETIC malformed record from the DLT replay check; whether the Phase 6 drill's app
  dead-lettered it is [UNVERIFIED] (no log line found).
- redis, prometheus, grafana running; cassandra stopped. Never `down -v` without asking. The user's uncommitted
  `.vscode/settings.json` change is theirs: do not commit it.

**Inputs for Phase 7** (Cache replacement, Redis to Dragonfly): the cache now has two key namespaces
(`ent:v1:` and `ent:scylla:v1:`), budget keys need `noeviction` (`RedisBudgetGuard` checks it), and the budget ledger
uses Lua scripts (`budget/*.lua`): the plan asks to review Lua behaviour on Dragonfly. Open issues owned by Phase 8:
shadow "not connected" counted as errors, ScyllaDB reads with the 1 s write timeout.

**Next action:** wait for "go". On "go": read Initiative 2, Phase 7 in `docs/PLAN.md`, add `## Initiative 2, Phase 7`
with a `> WORK IN PROGRESS` marker to the HANDBOOK (after the Phase 6 section), and follow the loop: announce, build,
test, commit, push (CI must stay green). Watch the 16 GB of RAM: run only the stores a step needs.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it; never pipe mvn into head
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
# one test or experiment: mvn -B -pl <module> -am verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false \
#   -Dfailsafe.failIfNoSpecifiedTests=false -Dit.test=<Name> -Djacoco.skip=true
```
