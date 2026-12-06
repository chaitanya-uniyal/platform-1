# Handoff

**Status (2026-12-06, 12:30 IST):** Initiatives 1, 2 and **3a are done**, followed by the **open-issue sweep after
Initiative 3a** (HANDBOOK section of that name, before the Glossary): 57 open rows resolved, measured, or given an
owner or a reason; the open-issues table is now split into open (with an owner), kept by decision, limits of the lab,
resolved. **Waiting for the user**: the stretch modules 3b and 3c need an explicit yes; otherwise Initiative 4 is next
(also after the user's "go"). Initiative 4 owns most of what is still open.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` at production quality so the user can defend every part.
Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (Start here with the status table; Initiative 2 sections after
the "Initiative 1 completion audit"; Initiative 3a sections after the "Initiative 2 completion audit"; Glossary; Open
issues last). Data: `docs/data/` (`i3a-phase-7-*` for the latest phase).
Study books: `docs/initiative-1-notes/` and `docs/initiative-2-notes/` (each rebuilt by its `build.sh`).
Interview guides: `docs/initiative-1-interview-guide/` and `docs/initiative-2-interview-guide/` (each rebuilt and
checked by its `build.sh`; no code names, every number traceable). Initiative 3a has no study book or interview guide
yet (the earlier ones were made at the user's request after each initiative; ask).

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
- Phase 8: `metrics/` (`MetricsEndpoint` on 9466, `WorkMetrics`, `WorkTelemetry`, `CycleOutcome` +
  `OutcomePusher` to a Pushgateway at every work exit), `worker/WorkerEvents`; refresh Flyway V6 (`cycles.mode`
  WRITE|DRY_RUN, `cycles.from_key/to_key`, `shards.changed_rows` added by the lease renewal in each batch);
  `plan --plan.dry-run=true`, `--plan.from-key/--plan.to-key` (`plan/KeyRange`); `work.workers` default 2 (was 8).
  infra: `pushgateway` service (profile load), Prometheus jobs `refresh-work` (9466/9467) and `pushgateway`, alerts
  `RefreshShardsFailed`/`RefreshCycleNearInterval`/`RefreshCycleOverdue` (+ promtool tests), dashboard
  `refresh-pipeline.json`. Scripts `rollout_run.sh`, `capacity_run.sh` (`IN_DOCKER=1`, `STORE_CPUSET=`),
  `alert_drill.sh`, `verify_sample.sql`, `extrapolate.py`. Data `docs/data/i3a-phase-8-*`. KEY FINDING: the postgres
  container is pinned to `cpuset 1-2` (2 cores) by `infra/docker-compose.yml` since I1 Phase 8; that, not page
  writes, was the "2 workers" ceiling. Compose was left unchanged on purpose (comparability); `docker update
  --cpuset-cpus` is used per series and restored.
- Open items: no cache eviction (decided: TTL-bounded); readers' harm during an unchanged cycle (cause [UNVERIFIED];
  more store cores did not help); planning time at scale; the extrapolation assumes data in memory; the throttle cap
  was tuned on the 2-core store and is per process; postgres `/dev/shm` 64 MB (manual VACUUM: `SET
  max_parallel_maintenance_workers = 0`).

**State of the code** (last full `mvn -B clean verify` at e0091cf in a clean worktree, 2026-12-06 00:31 IST, 9 min 17 s:
0 failures; refresh-pipeline 67 / 71, 96.12% / 93.97%; see the HANDBOOK status line for every module):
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

**Local stack** (2026-12-06 12:30): postgres RECREATED in the sweep (volume kept: 5,599,962 SYNTHETIC entitlement
rows; `/dev/shm` 256 MB; the old `--cpus` quota gone; still `cpuset 1-2`, two cores; shared_buffers 128 MB, reset after
the sweep's test); discount-service Flyway at V16 locally: V17 (parity-gate-keyspace) and V18 (DELETE guard) are applied
the next time discount-service starts against it; schema `refresh` V7 (cost models 1-2; model 3 from the sweep's
calibrate was deleted), cycles 1-98 all DONE, entitlements equal the history except the 50,999 rows newer than it; event
versions up to 93,017,004 (later events use `max(version) + 1`); snapshot 1 recorded by drill 5, kept until
2027-01-02, backs no deletion. ScyllaDB (CQL V3) far behind PostgreSQL in `updated_at` (OLD_ONLY refresh runs): run a
backfill or reconcile before any I2 drill or parity scan. redis, dragonfly, kafka, prometheus (refresh jobs and rules
loaded), grafana, pushgateway running; app and toxiproxy stopped. Baseline switches: OLD_ONLY, new-store-reads 0%
shadow off, cache-writes REDIS_ONLY. Tombstones exist for stray IDs `drill-*`, `drill8-*-stray-*` (never reuse). Never
`down -v`. Do not commit the user's `.vscode/settings.json`.

**Rebuilding a book:** `build.sh` re-stamps the PDF, so its bytes change on every run; if nothing else changed,
restore it with `git checkout -- <pdf>`. Never `pgrep -f` for a drill from a loop whose own command line contains the
same text (it matches itself and never ends).

**Build outside VS Code's reach:** tests on a scratchpad copy (`rsync ... --exclude target --exclude .git` then `mvn`),
drills and final verification in a git worktree. A partial build needs `-Djacoco.skip=true`. Do not run Testcontainers
while a drill runs (8 GB Docker VM).

**Next action:** none until the user answers. Initiative 3a closed at 5fb0286; the sweep after it ended with this
handoff. The user was asked whether to build the stretch modules 3b and 3c or go to Initiative 4. For 3b/3c, read their sections in `docs/PLAN.md`
(Initiative 3) and follow CLAUDE.md's loop with a new HANDBOOK section per phase. For Initiative 4, read its section
(scenarios a-g) the same way.
Experiment practice that worked in 3a: jars built in a clean git worktree; scripts run from a scratchpad copy (never
edit a script bash is running); no Testcontainers while an experiment runs; separate each resource when explaining a
plateau (`capacity_run.sh IN_DOCKER=1`, `STORE_CPUSET=`).

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it; never pipe mvn into head
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
```
