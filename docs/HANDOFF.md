# Handoff

**Status (2026-12-02):** Initiative 1 is done. Initiative 2, Phases 1-7 are done (Phase 7: cache replacement, Redis
to Dragonfly; HANDBOOK section "Initiative 2, Phase 7"), plus the open-issue sweep. CI runs on GitHub (`origin` =
github.com/chaitanya-uniyal/platform-1, public; `gh` logged in) and is green at 9600d5a. **Waiting for the user's "go"**
before Initiative 2, Phase 8 ("Failure drills"), the last phase of Initiative 2; after it, the Initiative 2
retrospective in the HANDBOOK. Do not start Phase 8 without "go".

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Order: Initiative 1 (done), then 2 (Phase 8 left), then 3a, then 4. Ask before the
stretch modules 3b and 3c.

**Where things live.** Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (Start here with
the status table; Initiative 2 sections after the "Initiative 1 completion audit"; "Open-issue sweep" between Phase 5
and Phase 6; Glossary; Open issues last). Raw data: `docs/data/` (`i2-phase-<n>-...`, `sweep-...`). Initiative 1 study
book and interview guide: `docs/initiative-1-notes/`, `docs/initiative-1-interview-guide/`.

**State of the code** (clean `mvn -B clean verify` at 7c967a3, 2026-12-02 20:47 IST, in a git worktree; later commits
are docs only): migration-core 10 + 12; discount-service 206 + 145, 93.74% lines / 82.60% branches; migration-toolkit
38 + 42, 94.49% / 93.22%; 18 Python tests OK; promtool rule tests SUCCESS. The integration suite also passes on
Dragonfly (`-Dtest.cache.server=dragonfly`: 137 run, 0 failed, 1 skipped).
- `migration-core` (library): `EntitlementRow`, `RowComparison` (5 classes incl. `MISSING_IN_OLD`), `RepeatTiers`,
  `ScyllaEntitlementStore`, CQL migrations V1/V2, the `TestScylla` test-jar.
- `discount-service`, Flyway V1-V13 (Flyway's PostgreSQL transactional lock is OFF: it deadlocks
  `CREATE INDEX CONCURRENTLY`):
  - Phase 4-5: dual writes (`dualwrite/`, strategy row `entitlement-write-strategy`, outbox, relay).
  - Phase 6 `cutover/`: `ReadCutover` (the cache's `EntitlementSource`; routes each user to PostgreSQL or ScyllaDB by
    flag `new-store-reads`, ABOVE the cache), `StoreShadow` (RowComparison + recheck). Redis keys `ent:v1:<user>`
    (PostgreSQL answers) and `ent:scylla:v1:<user>` (ScyllaDB answers). V12: `parity_scan_runs`, setting
    `parity-gate-max-age` (1 hour), guards (raise needs a recent PASS; a store is read only while written).
  - Phase 7 `cache/`: `CacheTiers` (Redis and Dragonfly; row `cache-writes` REDIS_ONLY|BOTH|DRAGONFLY_ONLY, flag
    `cache-dragonfly-reads`; under BOTH every fill and eviction goes to both tiers). V13 guards; entering BOTH needs
    `SET LOCAL cache.target_fresh = 'replica'|'flushed'` in the same transaction. `rollout/SettingSwitch` (row-backed
    enum switch) used by the write strategy and the cache writes. `RedisBudgetGuard` works on Dragonfly (INFO memory
    policy; start-time identity where there is no `run_id`).
  - Tests move the switches with `support/MigrationSteps` (raw UPDATEs that break the invariants are refused).
  - Earlier: V9 hash index (parity sampler), V10 `processed_events` age index, V11 `config_audit` + experiment freeze;
    sweep additions (`BudgetReconciler`, in-flight Redis reservations, `ProcessedEventsJanitor`, `CircuitBreaker`).
- `migration-toolkit`: `seed`, `scylla-migrate`, `bench*`, `backfill*`, `reconcile` (re-reads repairs), `parity-scan`
  (records its verdict in `parity_scan_runs`), `parity-sample`; `/metrics` on 9464 while a long command runs.
- infra: Compose (redis pinned `7.4.12-alpine`; `dragonfly` v2.1.0 under `--profile dragonfly` on 6380, always
  `--version_check=false`), Prometheus + rules, Grafana dashboards `discount-load` and `migration-parity`. Drill
  scripts: `infra/backfill/kill_drill.sh`, `infra/dualwrite/outage_drill.sh`, `infra/parity/parity_drill.sh`,
  `infra/cutover/cutover_drill.sh` (+ `metrics.py`), `infra/dragonfly/replica_drill.sh`, `switch_drill.sh`, `kv.py`.
  Load: `infra/load/run.sh`, `ab.sh` (k6 `USER_PREFIX`/`USER_PAD` select `usr-*` users).
- CI (`.github/workflows/ci.yml`): build + all tests + coverage floors, Python tests, promtool, image; `test-reports`
  artifact on failure. Push `main` after each committed step and check the run (`gh run list`, `gh run view <id>
  --log-failed`). A newer push cancels a running one (concurrency group); that is not a failure.

**Build outside VS Code's reach.** The editor's Java extension compiles into the same `target/classes` and has written
broken classes there before.
- Tests during work: a scratchpad copy, e.g. a helper `mvnx.sh`:
  `rsync -a --delete --exclude target --exclude .git <repo>/ <scratchpad>/tree/ && cd <scratchpad>/tree && mvn -B "$@"`
  (with `JAVA_HOME=$(/usr/libexec/java_home -v 21)`).
- Drills and final verification: `git worktree add --detach <scratchpad>/wt HEAD`, build there, then remove it.
- Do not run Maven or Testcontainers during a load measurement (CPU), and do not touch `infra/` while `ab.sh` runs
  (`run.sh` refuses a dirty harness).
- Check with `command grep -rla 'Unresolved compilation' */target/classes`.
- A partial build reports only its own coverage; add `-Djacoco.skip=true` to it.
- A second constructor on a `@ConfigurationProperties` record needs `@ConstructorBinding`.
- zsh does not split words in a variable (`R="docker exec x redis-cli"; $R ...` fails): use shell functions.
- Check the battery before a long load run (`pmset -g batt`); run only on AC.

**Local stack** (Docker Compose `infra/docker-compose.yml`), checked 2026-12-02 21:10 IST:
- postgres: 5,599,962 SYNTHETIC entitlements, Flyway at V13; `entitlement-write-strategy` OLD_ONLY; `new-store-reads`
  0%, shadow off; `cache-writes` REDIS_ONLY; `cache-dragonfly-reads` 0%; `parity-gate-max-age` 1 hour; outbox empty;
  `parity_scan_runs` 7 runs (PASS x5 from Phase 6, then Phase 7's FAIL and PASS). Users usr-0000001..usr-0005000
  carry versions 80,000,000+ (Phase 7 drill events): later drill events need versions above 80,005,000.
- ScyllaDB `discount.entitlements` equal to PostgreSQL (`parity-scan` PASS on 2026-12-02 after `reconcile` repaired
  the 5,000 rows the Phase 7 drill wrote under OLD_ONLY). Tombstones exist for `drill-stray-1..5` and
  `drill-drill-3-stray-1..5`: never reuse those IDs.
- redis 7.4.12 and dragonfly (master) both empty.
- Kafka container still runs 3.8.1 (Compose says 3.9.1; recreating it drops its topics, so it was left to the user).
  Whether the one SYNTHETIC malformed record from the DLT replay check was dead-lettered is [UNVERIFIED].
- Running: postgres, redis, dragonfly, scylla, kafka, prometheus, grafana. Stopped: the Compose `app` (exit 143 after
  the A/B), cassandra. Never `down -v` without asking. The user's uncommitted `.vscode/settings.json` change is
  theirs: do not commit it.

**Inputs for Phase 8** (plan: kill the new store partway through the backfill and confirm the checkpoint resumes;
inject write failures into the dual-write path and confirm the parity dashboard shows them; corrupt a handful of rows
in the new store and confirm the checker finds exactly those; practise the rollback at every cutover percentage).
Open issues it owns: shadow "not connected" counted as errors; ScyllaDB reads use the 1 s write timeout; drills with
the app on the host hit Docker Desktop's port proxy (`dial: i/o timeout`; run the app in a container for drills).
Several of these drills exist in part (Phase 3 kill drill, Phase 4 outage drill, Phase 5 parity drill, Phase 6
cutover drill): Phase 8 should run them as one set against the current code and close the gaps, not re-invent them.

**Next action:** wait for "go". On "go": read Initiative 2, Phase 8 in `docs/PLAN.md`, add `## Initiative 2, Phase 8`
with a `> WORK IN PROGRESS` marker to the HANDBOOK (after the Phase 7 section), and follow the loop: announce, build,
test, commit, push (CI must stay green). Watch the 16 GB of RAM: run only the stores a step needs. When Phase 8 ends,
also write the Initiative 2 retrospective (CLAUDE.md) and stop for the user.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it; never pipe mvn into head
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
# one test or experiment: mvn -B -pl <module> -am verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false \
#   -Dfailsafe.failIfNoSpecifiedTests=false -Dit.test=<Name> -Djacoco.skip=true
# every integration test on Dragonfly: add -Dtest.cache.server=dragonfly
```
