# Handoff

**Status (2026-12-02, 22:45 IST):** Initiative 1 done; Initiative 2 Phases 1-7 done; **Initiative 2, Phase 8 ("Failure
drills") IN PROGRESS** (the user said "go"). After Phase 8: finish its HANDBOOK section, write the Initiative 2
retrospective, run the full suite, update "Start here", STOP for the user (do not start Initiative 3a without "go").

**Goal.** Build the Promotions Platform from `docs/PLAN.md` at production quality so the user can defend every part.
Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (section "Initiative 2, Phase 8: Failure drills" after Phase 7,
with `> WORK IN PROGRESS` raw notes under "Wrong assumptions" and "Errors"; they must be turned into the final fixed
subheadings). Data: `docs/data/i2-phase-8-*`.

**Phase 8 so far** (all pushed to origin/main; CI green at bd6f940, later pushes to check with `gh run list`):
- cf4af1e `infra/drills/` harness: `build.sh` (worktree build of HEAD + app image tagged with the commit; prints
  exports), `lib.sh` (app in its Compose container, k6 on the Compose network, toolkit in a pinned container,
  toxiproxy helpers, parity-sample on the host), Compose: app gets `SCYLLA_CONTACT_POINTS` (`APP_SCYLLA`), service
  `toxiproxy` (profile `faults`, ghcr.io/shopify/toxiproxy:2.12.0, API 127.0.0.1:8474); `metrics.py window` reports
  evaluate p50/p99/p99.9.
- Drill 1 `backfill_store_kill.sh`: found acknowledged-write loss behind the checkpoint (46 rows) -> d26b193 safe resume
  point (`backfill.durability-window` 15 s, CQL V3 + migrator's idempotent `ALTER TABLE ... ADD`), bd6f940 SIGTERM hook
  waits for the RESULT line + coverage tests. After-run (d26b193) PASS. Part A (source under 1,000/s load): evaluate
  p99 1.34 ms none / 1.45 ms at 20,000 rows/s / 2.59 ms unlimited (~99k rows/s); PostgreSQL CPU 2.5% / 5.2% / 14.8%.
- Drill 2 `dualwrite_faults.sh` (+ dashboard panels, 3990f63): link cut -> dashboard/alert showed it, outbox drained
  11.3 s after; half-success bug (PostgreSQL never caught up under DUAL_NEW_PRIMARY) -> da42483 `catchUpOld`.
- Drill 3 `corrupt_rows.sh`: invalid row (version 0) crashed scan + reconcile; reconcile copied a corrupt row into
  PostgreSQL -> 3bb8c53 `INVALID_IN_NEW` class, `ReconcileJob.Directions` (+ `--reconcile.to-old`), rebuild = TRUNCATE +
  backfill.
- Evidence before the fixes: `docs/data/i2-phase-8-drill{1,2,3}-*-before-fix-2026-12-02.txt`; drill 1 after:
  `i2-phase-8-drill1-backfill-store-kill-2026-12-02.txt`.

**Uncommitted in the working tree (the next step, tested: discount-service 207 unit + DualWriteIT/ReadCutoverIT green):**
read path fixes: `dual-write.read-timeout` 50 ms (`DualWriteProperties`, `application.yml`), `ScyllaEntitlementStore.find(
userId, Duration)`, `ReadCutover` uses it for served and shadow reads; `StoreShadow` counts "not connected" as
`skipped{reason=not_connected}` (queue full = `reason=queue_full`); tests updated. Plus `infra/drills/cutover_rollback.sh`
(drill 4: rollback at 1/10/50/100% under load, write-strategy rollback from DUAL_NEW_PRIMARY, slow ScyllaDB +500 ms).

**Next actions:**
1. Drill 4 "before" dev run was started at 22:45 on 3bb8c53 (`infra/drills/results/rollback/before-1` in the scratchpad
   dev copy). Save its drill.txt to `docs/data/i2-phase-8-drill4-rollback-before-fix-2026-12-02.txt`.
2. Commit the read-path fix + drill 4 script; push; check CI.
3. Recorded runs on the final commit from the worktree (`eval "$(infra/drills/build.sh <scratch>/wt)"`, then run
   `<scratch>/wt/infra/drills/<drill>.sh <run>`): drill 4 (after the read-timeout fix), drill 2 and drill 3 (after their
   fixes). Save each drill.txt to `docs/data/i2-phase-8-drill<n>-...-2026-12-02.txt`.
4. Full `mvn -B clean verify` in a worktree + Python tests + promtool; record counts and coverage.
5. HANDBOOK: final Phase 8 section (all fixed subheadings; Measurements with commands/hardware/date), the Initiative 2
   retrospective after Phase 8, Open issues (close: shadow not-connected, read timeout, host port proxy, backfill rate
   limit vs live source; add new ones), Glossary terms (safe point, durability window, half-success, INVALID_IN_NEW),
   "Start here" status table + architecture lines. Then overwrite this HANDOFF and STOP for the user (3-5 lines).

**Rules learned this phase:** never edit a drill script while bash runs it (bash reads scripts by offset): dev runs
use `<scratch>/devrun.sh <drill>.sh <run>` (rsync copy without .git, code=dev-copy), recorded runs use the worktree.
Do not run Testcontainers while a drill runs (8 GB Docker VM). A partial Maven build needs `-Djacoco.skip=true`.

**Local stack now:** postgres (5,599,962 SYNTHETIC rows, Flyway V13; users usr-0100001..0130100 carry versions 90M+,
usr-0200001..05 91M+; drill 4 uses usr-0300001..0305000 at 92M+), ScyllaDB (CQL V3 applied; equal to PostgreSQL after
each drill's final scan), redis, dragonfly, kafka, prometheus, grafana; toxiproxy started/stopped by drills. Baseline
switches: OLD_ONLY, new-store-reads 0% shadow off, cache-writes REDIS_ONLY. Never `down -v`. Do not commit
`.vscode/settings.json` (the user's).

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # in a worktree; log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
```
