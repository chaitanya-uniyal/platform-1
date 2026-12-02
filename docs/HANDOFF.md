# Handoff

**Status (2026-12-02):** Initiative 1 is done. Initiative 2, Phases 1-7 are done (Phase 7: cache replacement, Redis
to Dragonfly; HANDBOOK section "Initiative 2, Phase 7"), plus the open-issue sweep. CI runs on GitHub (`origin` =
github.com/chaitanya-uniyal/platform-1; `gh` logged in) and is green. **Waiting for the user's "go"** before
Initiative 2, Phase 8 ("Failure drills"), the last phase of Initiative 2 (then its retrospective). Do not start
Phase 8 without "go".

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Order: Initiative 1 (done), then 2 (in progress), then 3a, then 4. Ask before the
stretch modules 3b and 3c.

**Where things live.** Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (Start here with
the status table; Initiative 2 sections after the "Initiative 1 completion audit"; then "Open-issue sweep"; Glossary;
Open issues). Raw data: `docs/data/` (`i2-phase-<n>-...`, `sweep-...`). Initiative 1 study book and interview guide:
`docs/initiative-1-notes/`, `docs/initiative-1-interview-guide/`.

**State of the code** (clean `mvn -B clean verify` at 7c967a3, 2026-12-02 20:47 IST, in a git worktree: migration-core
10 + 12; discount-service 206 + 145, 93.74% lines / 82.60% branches; migration-toolkit 38 + 42, 94.49% / 93.22%;
18 Python tests OK; promtool rule tests SUCCESS).
- `migration-core` (library): `EntitlementRow`, `RowComparison` (5 classes incl. `MISSING_IN_OLD`), `RepeatTiers` (the
  one copy of the tier thresholds), `ScyllaEntitlementStore`, CQL migrations V1/V2, the `TestScylla` test-jar.
- `discount-service`: Phase 6 `cutover/` (`ReadCutover` = the cache's `EntitlementSource`, routes per user above the
  cache; `StoreShadow`); Redis keys `ent:v1:<user>` (PostgreSQL) and `ent:scylla:v1:<user>` (ScyllaDB). Flyway V1-V12
  (V12: `parity_scan_runs`, flag `new-store-reads`, setting `parity-gate-max-age`, guard triggers; tests move the
  switches with `support/MigrationSteps`, raw UPDATEs are refused). Phase 7: `cache/CacheTiers` (Redis and Dragonfly;
  row `cache-writes` REDIS_ONLY|BOTH|DRAGONFLY_ONLY, flag `cache-dragonfly-reads`; entering BOTH needs
  `SET LOCAL cache.target_fresh = 'replica'|'flushed'`), V13, `rollout/SettingSwitch`; `RedisBudgetGuard` works on
  Dragonfly. `-Dtest.cache.server=dragonfly` runs every IT on Dragonfly. Earlier: Flyway V1-V11 (V9 hash index for the parity sampler; V10 `processed_events` age index; V11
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
- postgres: 5,599,962 SYNTHETIC entitlements, Flyway at V13; strategy `OLD_ONLY`; `new-store-reads` 0%, shadow off;
  `cache-writes` REDIS_ONLY, `cache-dragonfly-reads` 0%; outbox empty; `parity_scan_runs` holds 5 PASS runs (Phase 6).
  Users usr-0000001..usr-0005000 carry versions 80,000,000+ (Phase 7 drill events `dragonfly-switch-1-*`, applied in
  OLD_ONLY; ScyllaDB repaired afterwards with `reconcile`). Later drills need versions above 80,005,000.
- redis 7.4.12 and dragonfly v2.1.0 (`--profile dragonfly`, port 6380) both empty, Dragonfly a master.
- ScyllaDB `discount.entitlements` equal to PostgreSQL (`parity-scan` PASS on 2026-12-02 after the Phase 7 repair of
  5,000 stale rows). Tombstones exist for `drill-stray-1..5` and `drill-drill-3-stray-1..5`: never reuse those IDs.
- Kafka container still runs 3.8.1 (Compose says 3.9.1; recreating it drops its topics, so it was left to the user).
  `orders.placed` held one SYNTHETIC malformed record from the DLT replay check; whether the Phase 6 drill's app
  dead-lettered it is [UNVERIFIED] (no log line found).
- redis, prometheus, grafana running; cassandra stopped. Never `down -v` without asking. The user's uncommitted
  `.vscode/settings.json` change is theirs: do not commit it.

**Inputs for Phase 8** (Failure drills; plan: kill the new store mid-backfill and resume; inject dual-write failures
and see them on the parity dashboard; corrupt rows and have the checker find exactly those; practise the rollback at
every cutover percentage). Open issues it owns: shadow "not connected" counted as errors; ScyllaDB reads use the 1 s
write timeout; drills with the app on the host hit Docker Desktop's port proxy (`dial: i/o timeout`): run the app in a
container for drills. Drill scripts to reuse: `infra/backfill/kill_drill.sh`, `infra/dualwrite/outage_drill.sh`,
`infra/parity/parity_drill.sh`, `infra/cutover/cutover_drill.sh`, `infra/dragonfly/switch_drill.sh`.

**Next action:** wait for "go". On "go": read Initiative 2, Phase 8 in `docs/PLAN.md`, add `## Initiative 2, Phase 8`
with a `> WORK IN PROGRESS` marker to the HANDBOOK (after the Phase 7 section), and follow the loop: announce, build,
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
