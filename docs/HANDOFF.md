# Handoff

**Status (2026-12-05, 21:15 IST):** Initiatives 1 and 2 are done (with their audits, study books and interview guides).
**Initiative 3a, Phases 1-7 are done** (order histories and the old job; the cost-based shard planner; the worker
pool with leases; the checkpoint table; idempotent writes stamped with `cycle_id`; the write throttle with backpressure;
failure testing with a no-gaps/no-duplicates verifier, all measured). **Waiting for the user's "go"** before Phase 8
(capacity model: throughput at real scale, extrapolated to 100 million users, labelled as an extrapolation, the first
bottleneck). Phase 8 is the last of 3a: it closes Initiative 3a (retrospective). Ask before the stretch modules 3b and
3c. Initiative 4 comes after 3a.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` at production quality so the user can defend every part.
Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (Start here with the status table; Initiative 2 sections after
the "Initiative 1 completion audit"; Initiative 3a sections after the "Initiative 2 completion audit"; Glossary; Open
issues last). Data: `docs/data/` (`i3a-phase-7-*` for the latest phase).
Study books: `docs/initiative-1-notes/` and `docs/initiative-2-notes/` (each rebuilt by its `build.sh`).
Interview guides: `docs/initiative-1-interview-guide/` and `docs/initiative-2-interview-guide/` (each rebuilt and
checked by its `build.sh`; no code names, every number traceable).

**Initiative 3a so far** (HANDBOOK section "Initiative 3a, Phase 1", its narrative-to-phase map, data files
`docs/data/i3a-phase-1-*`):
- `refresh-pipeline` module (`com.platform1.discount.refresh`): commands `seed-orders`, `old-job`; Flyway schema
  `refresh` (own history), V1 `refresh.order_history`; `compute/EntitlementRecompute` (reuse it in the pipeline);
  `infra/refresh/` measurement scripts (`old_job_run.sh`, `old_job_kill80.sh`, `probe.sh`).
- Moved to migration-core: `SyntheticPopulation`/`PopulationParameters`/`SyntheticUser` (package unchanged) and
  `CountableOrders` (`FirstOrderPolicy` delegates). migration-toolkit branch floor is now 0.92 (reason in its pom).
- Phase 2: commands `calibrate`, `plan`, `measure-plan`; Flyway V2 (`refresh.cost_models`, `refresh.cycles`,
  `refresh.shards`); `process/RangeProcessor` (the unit of work, behind `RangeWork`: Phase 3's workers call it per
  shard); `plan/ShardPlanner` (pure). Default `plan.shards` 1,000. Local DB: cost models 1-2, cycles 1-4 (64 and 1,000
  shards, COST and EQUAL_USERS) with measured shard times.
- Phase 3: `work` (`worker/LeaseStore`, `Worker`, `WorkCommand`), Flyway V3 (lease columns on `refresh.shards`,
  cycle statuses PLANNED/RUNNING/DONE), `process/BatchGuard` (the lease renewal runs first in every write batch).
  Scripts `infra/refresh/work_scaling.sh`, `work_kill.sh`, `wait_sample.sh`. Local DB: cycles 5-15 run (DONE); 14 is
  the discarded kill run. Measured: 2 workers 1.8x faster than 1, flat beyond (store page writes).
- Phase 4: Flyway V4 (`state`, `last_key`, `heartbeat_at`, `failures`, `last_error`, `failed_at` on
  `refresh.shards`); the checkpoint is written by the lease renewal inside each batch; `--work.retry-failed=true`,
  `work.max-failures` (3). Script `infra/refresh/work_restart.sh`. Local DB: cycle 16 (the restart experiment, DONE).
- Phase 5: discount-service Flyway V16 (`entitlements.refresh_cycle_id`, applied live), refresh V5 (one RUNNING
  cycle); `process/WriteRule` + the upsert's WHERE (write only what changes); scripts `infra/refresh/cycle_run.sh`,
  `drift.sql`. Local DB: cycles 17-22 DONE; 14,943 rows carry stamp 22 (the drift repair).
- Phase 6: `throttle/TokenBucket`, `throttle/AdaptiveThrottle`, `throttle/ThrottleProperties` (`throttle.*`: cap
  10,000 rows/s per process, floor 2,000, cut x0.5 after 2 one-second windows in a row above 100 us/row, +1,000 per
  healthy window), `process/WriteThrottle`; `RangeProcessor` waits for the throttle between the batch's read and its
  write transaction; `WorkCommand` refuses `workers x batch-size / lowest rate > lease-ttl / 2`; RESULT has
  `throttle_*`; `--logging.level.com.platform1.discount.refresh.throttle=DEBUG` prints every window. Scripts
  `infra/refresh/rule_change.sql` (SYNTHETIC rule change), `throttle_run.sh` (cycle under the read probe,
  `SLOW_STORE=`), `rate_sweep.sh`, `slow_store.sh`. Local DB: cycles 23-36 DONE; entitlements equal the history again.
- Phase 7: `infra/refresh/verify_cycle.sql` (8 checks, a verdict), `infra/refresh/failure_run.sh` (kill | pause <s>
  | expire <rounds>; `AUDIT=1` = temporary trigger in schema `lab_audit`, dropped on exit, counts committed writes:
  `pg_stat_user_tables` also counts rolled-back writes); `worker/SessionTimeoutDataSource` (every work session:
  `idle_in_transaction_session_timeout` = lease ttl, the fix for a worker frozen inside its batch); `Worker` treats an
  error after the lease is gone as a lost lease. `FailureIT` (audit trigger, 4 tests). Local DB: cycles 37-45 DONE.
- Open items: no cache eviction (decided: TTL-bounded); the read-side ceiling at about 2 workers, reads not paced (an
  unchanged cycle raises read p99 2.0 -> 11.2 ms) and planning time at scale (Phase 8); alerting on FAILED shards
  (Phase 8); throttle cap per process; postgres `/dev/shm` 64 MB (manual VACUUM: `SET
  max_parallel_maintenance_workers = 0`).

**State of the code** (last full `mvn -B clean verify` at e7c5ce7 in a clean worktree, 2026-12-03: 0 failures; see the
HANDBOOK status line for counts and coverage):
- `migration-core`: `EntitlementRow` (IllegalArgumentException for every invalid row), `RowComparison` (6 classes incl.
  `INVALID_IN_NEW`), `ScyllaEntitlementStore` (`find(userId, timeout)`), CQL V1-V3 (V3: backfill safe point), the
  migrator (idempotent `ALTER TABLE ks.t ADD (...)`).
- `discount-service` (Flyway V1-V15; V14 = the flip's safety window, "old store behind" state, snapshot registry,
  TRUNCATE guard, undeletable switch rows; V15 = `switch-propagation` 30 s): `Entitlement.updatedAt` at microseconds; `catchUpOld` (DUAL_NEW_PRIMARY retry
  completes PostgreSQL); `dual-write.read-timeout` 50 ms for request-path ScyllaDB reads; shadow "not connected" =
  `skipped{reason=not_connected}`.
- `migration-toolkit`: backfill resumes from a safe point >= `backfill.durability-window` (15 s) old; the SIGTERM hook
  waits for the RESULT line; reconcile repairs follow the write strategy (`Directions`, `--reconcile.to-old=true`
  override); parity readers report unmappable rows as `INVALID_IN_NEW`.
- `migration-toolkit` `decommission/`: `decommission-snapshot`, `-delete --decommission.snapshot-id=N`, `-restore`,
  `-purge --decommission.snapshot-id=N` (`--decommission.snapshot-dir`).
- `infra/drills/`: `build.sh <dir> [commit]`, `lib.sh` (`TOOLKIT_MOUNT`), drills `backfill_store_kill.sh`,
  `dualwrite_faults.sh`, `corrupt_rows.sh`, `cutover_rollback.sh`, `flip_decommission.sh` (drill 5, about 17 min). Compose: `toxiproxy` (profile `faults`), app `SCYLLA_CONTACT_POINTS`
  (`APP_SCYLLA`). Dashboard `migration-parity` has dual-write and outbox panels.
- CI (`.github/workflows/ci.yml`): check the latest pushes with `gh run list`.

**How to run drills:** `eval "$(infra/drills/build.sh <scratch>/wt)"`, then run `<scratch>/wt/infra/drills/<drill>.sh
<new-run-name>` (never edit a script while bash runs it; a run name must be new: event IDs are deduplicated). Drills
start from and return to the baseline switches and restore them on failure (drills 2, 4 and 5).

**Local stack** (2026-12-05): postgres (5,599,962 SYNTHETIC entitlement rows, Flyway V15; schema `refresh` V1 with
20,000,300 SYNTHETIC orders and V2 plan tables; `entitlements` bloated by the old-job, calibrate and measure-plan
runs (all rewrite `updated_at`), autovacuum handles it; event
versions up to 93,017,004: later events use `max(version) + 1`; snapshot 1 recorded by drill 5, kept until
2027-01-02, backs no deletion), ScyllaDB (CQL V3; equal to PostgreSQL EXCEPT `updated_at` on about 4.9 million rows
the refresh runs rewrote under OLD_ONLY: run a backfill or reconcile before any I2 drill or parity scan), redis,
dragonfly, kafka, prometheus, grafana running; app and toxiproxy stopped. The postgres container carries
`--cpus 10` (= all 10 CPUs of the Docker VM) since the I3a Phase 6 experiments: `docker update --cpus 0` cannot remove a
limit; only recreating the container (`docker compose -f infra/docker-compose.yml up -d --force-recreate postgres`, data
kept in the volume) returns it to "no limit". The I3a Phase 6 runs made about 39.6 million entitlement row updates (13 rule changes and their repairing cycles; the cycles set updated_at), so ScyllaDB is further behind (still OLD_ONLY). Baseline switches: OLD_ONLY,
new-store-reads 0% shadow off, cache-writes REDIS_ONLY. Tombstones exist for stray IDs `drill-*`,
`drill8-*-stray-*` (never reuse). Never `down -v`. Do not commit the user's `.vscode/settings.json`. The laptop ran
on battery for the I3a Phase 1 measurements (recorded in the data files).

**Rebuilding a book:** `build.sh` re-stamps the PDF, so its bytes change on every run; if nothing else changed,
restore it with `git checkout -- <pdf>`. Never `pgrep -f` for a drill from a loop whose own command line contains the
same text (it matches itself and never ends).

**Build outside VS Code's reach:** tests on a scratchpad copy (`rsync ... --exclude target --exclude .git` then `mvn`),
drills and final verification in a git worktree. A partial build needs `-Djacoco.skip=true`. Do not run Testcontainers
while a drill runs (8 GB Docker VM).

**Next action:** the user said "go" for Phase 8 on 2026-12-05; the session handed off at the context limit before
starting it (no Phase 8 code or HANDBOOK section yet). Start Phase 8 of 3a directly (no new "go" needed): add its
HANDBOOK section with a `> WORK IN PROGRESS` marker (before "## Glossary", as for Phases 5-7) and follow the loop.
Scope (`docs/PLAN.md` step 8 plus what earlier phases deferred, HANDBOOK narrative-to-phase map and Open issues):
1. **Metrics and dashboard.** A `/metrics` endpoint for `work` (copy the pattern of migration-toolkit's
   `metrics/MetricsEndpoint`: JDK HttpServer, Micrometer Prometheus registry, port 9466 so it does not clash with the
   toolkit's 9464/9465; a new dependency set needs a decisions-table row): shards by state, users and rows written,
   throttle rate, cuts, waits, leases lost. Prometheus job (`infra/prometheus/prometheus.yml`, host.docker.internal),
   an alert on FAILED shards (`infra/prometheus/rules.yml` + `rules_test.yml`, promtool), a Grafana dashboard
   (`infra/grafana/dashboards/`). The runtime TREND across cycles lives in `refresh.cycles` (started_at, finished_at):
   only a Prometheus datasource is provisioned today; either add a PostgreSQL datasource for that panel or record the
   last cycle's duration in a metric while `work` runs (decide, record why).
2. **Dry run** (`work --work.dry-run=true` or a `dry-run` command: compute, compare with the current rows, write
   nothing but the leases/checkpoints and a per-shard "would change" count). Compare with the old job: run `old-job`
   (about 140 s, rewrites every row's updated_at, 3.3 GB WAL), then a dry run must find 0 rows to change. A small
   slice before everyone (plan bounds such as `--plan.from-key/--plan.to-key`; `verify_cycle.sql`'s tiling check
   assumes a full key space). The old job stays as the fallback (runbook).
3. **Capacity model.** Measure at real scale (5,000,000 users, 20,000,300 orders): planning time (Phase 2: 15.7-16.3 s
   for the counts, about 5 min at 100 million), an unchanged cycle and a 25% rule-change cycle vs workers (1/2/4/8)
   and vs the throttle; where the time goes (`wait_sample.sh`, postgres CPU, JVM CPU) to settle the [UNVERIFIED]
   read-side ceiling at about 2 workers; read harm per worker count (`throttle_run.sh`, the unchanged cycle raised read
   p99 2.0 -> 11.2 ms with 8 workers). Extrapolate to 100 million users (x20), LABELLED AS AN EXTRAPOLATION every time,
   name the first bottleneck (candidates: the store's write rate under the throttle cap; the read side; planning time;
   the full output check). Record every assumption.
4. **Runbook** as a HANDBOOK subsection (only the four doc files may exist): start a cycle, watch it, a FAILED shard
   (`--work.retry-failed=true`), a stuck shard, fall back to the old job, verify (`verify_cycle.sql`, sampled at scale).
5. Close Phase 8 (all fixed subheadings), then the **Initiative 3a retrospective** at the end of its phases (CLAUDE.md),
   then STOP and ask the user before the stretch modules 3b and 3c (or Initiative 4).
Experiment set-up that works: a 25% SYNTHETIC rule change (`rule_change.sql`, about 30-96 s) + `VACUUM` with
`SET max_parallel_maintenance_workers = 0`; jars built in a clean git worktree; scripts run from a scratchpad copy
(never edit a script bash is running); no Testcontainers while an experiment runs.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it; never pipe mvn into head
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
```
