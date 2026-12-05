# Handoff

**Status (2026-12-05):** Initiative 1 and Initiative 2 (Phases 1-8) are done, and so are the Initiative 2 completion
audit (section "Initiative 2 completion audit" after the I2 retrospective: 46 of 49 VERIFIED, 3 PARTIAL), the
Initiative 2 study book (`docs/initiative-2-notes/`, 66 pages, identifier checker clean) and the Initiative 2 interview
guide (`docs/initiative-2-interview-guide/`, 40 pages, check PASS). All pushed; CI green on 720c0fe (run 47357300945).
**Waiting for the user's "go"** before Initiative 3a (data pipelines). Ask before the stretch modules 3b and 3c.
Initiative 4 comes after 3a.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` at production quality so the user can defend every part.
Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md` (Start here with the status table; Initiative 2 sections after
the "Initiative 1 completion audit"; Glossary; Open issues last). Data: `docs/data/` (`i2-phase-8-*` for this phase).
Study books: `docs/initiative-1-notes/` and `docs/initiative-2-notes/` (each rebuilt by its `build.sh`).
Interview guides: `docs/initiative-1-interview-guide/` and `docs/initiative-2-interview-guide/` (each rebuilt and
checked by its `build.sh`; no code names, every number traceable).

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

**Local stack** (2026-12-03): postgres (5,599,962 SYNTHETIC rows, Flyway V15; event versions up to 93,017,004: later
events use `max(version) + 1`; snapshot 1 recorded by drill 5, kept until 2027-01-02, backs no deletion), ScyllaDB
equal to PostgreSQL (CQL V3; final parity-scan PASS of drill 5 run-2), redis, dragonfly, kafka, prometheus, grafana running; app and toxiproxy stopped. Baseline switches:
OLD_ONLY, new-store-reads 0% shadow off, cache-writes REDIS_ONLY. Tombstones exist for stray IDs `drill-*`,
`drill8-*-stray-*` (never reuse). Never `down -v`. Do not commit the user's `.vscode/settings.json`. The laptop ran
on battery for drills 3-4 and the final runs (recorded in the data files).

**Rebuilding a book:** `build.sh` re-stamps the PDF, so its bytes change on every run; if nothing else changed,
restore it with `git checkout -- <pdf>`. Never `pgrep -f` for a drill from a loop whose own command line contains the
same text (it matches itself and never ends).

**Build outside VS Code's reach:** tests on a scratchpad copy (`rsync ... --exclude target --exclude .git` then `mvn`),
drills and final verification in a git worktree. A partial build needs `-Djacoco.skip=true`. Do not run Testcontainers
while a drill runs (8 GB Docker VM).

**Next action:** wait for "go". On "go": read Initiative 3 (3a) in `docs/PLAN.md`, add its first phase section to the
HANDBOOK with a `> WORK IN PROGRESS` marker, and follow the loop (announce, build, test, commit, push, CI green).

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it; never pipe mvn into head
python3 -m unittest discover -s discount-service/analysis -v
docker run --rm --entrypoint promtool -v "$PWD/infra/prometheus:/etc/prometheus:ro" prom/prometheus:v3.5.0 test rules /etc/prometheus/rules_test.yml
```
