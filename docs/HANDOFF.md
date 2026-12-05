# Handoff

**Status (2026-12-05):** Initiatives 1 and 2 are done (with their audits, study books and interview guides).
**Initiative 3a, Phase 1 is done** (synthetic order histories and the old job, measured). **Waiting for the user's
"go"** before Phase 2 (shard planner sized by measured cost). Ask before the stretch modules 3b and 3c. Initiative 4
comes after 3a.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` at production quality so the user can defend every part.
Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (Start here with the status table; Initiative 2 sections after
the "Initiative 1 completion audit"; Initiative 3a sections after the "Initiative 2 completion audit"; Glossary; Open
issues last). Data: `docs/data/` (`i3a-phase-1-*` for the latest phase).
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
- Open items owned by Phase 5: the refresh rewrites unchanged rows (WAL, bloat) and does not evict Redis.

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
20,000,300 SYNTHETIC orders; `entitlements` bloated to 1,414 MB by five old-job runs, autovacuum handles it; event
versions up to 93,017,004: later events use `max(version) + 1`; snapshot 1 recorded by drill 5, kept until
2027-01-02, backs no deletion), ScyllaDB (CQL V3; equal to PostgreSQL EXCEPT `updated_at` on about 4.9 million rows
the old job rewrote under OLD_ONLY: run a backfill or reconcile before any I2 drill or parity scan), redis,
dragonfly, kafka, prometheus, grafana running; app and toxiproxy stopped. Baseline switches: OLD_ONLY,
new-store-reads 0% shadow off, cache-writes REDIS_ONLY. Tombstones exist for stray IDs `drill-*`,
`drill8-*-stray-*` (never reuse). Never `down -v`. Do not commit the user's `.vscode/settings.json`. The laptop ran
on battery for the I3a Phase 1 measurements (recorded in the data files).

**Rebuilding a book:** `build.sh` re-stamps the PDF, so its bytes change on every run; if nothing else changed,
restore it with `git checkout -- <pdf>`. Never `pgrep -f` for a drill from a loop whose own command line contains the
same text (it matches itself and never ends).

**Build outside VS Code's reach:** tests on a scratchpad copy (`rsync ... --exclude target --exclude .git` then `mvn`),
drills and final verification in a git worktree. A partial build needs `-Djacoco.skip=true`. Do not run Testcontainers
while a drill runs (8 GB Docker VM).

**Next action:** wait for "go". On "go": Phase 2 of 3a (`docs/PLAN.md` "What you build" step 2): add its HANDBOOK
section with a `> WORK IN PROGRESS` marker, and follow the loop (announce, build, test, commit, push, CI green). Input:
the profile's section 5 (equal-count key ranges: the largest holds 64x the median's rows at 1,000 ranges; one user
has 937,375 orders).

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it; never pipe mvn into head
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
```
