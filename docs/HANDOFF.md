# Handoff

**Status (2026-11-30):** Initiative 1 is complete and audited. **Initiative 2, Phase 1 (seed realistic data) is
done. Waiting for the user's "go" before Phase 2** ("Schema design on ScyllaDB"). Do not start it without that.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. The order is Initiative 1 (done), then 2 (in progress), then 3a, then 4. Ask before
the stretch modules 3b and 3c.

**Where things live.**
- Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`.
- Everything learned: `docs/HANDBOOK.md`. Initiative 2 sections come after the "Initiative 1 completion audit",
  before the Glossary.
- Raw data: `docs/data/`. Initiative 2 files are named `i2-phase-<n>-...`.
- Initiative 1 study book and interview guide: `docs/initiative-1-notes/`, `docs/initiative-1-interview-guide/`
  (each has a `build.sh`).

**State.**
- New module `migration-toolkit` (package `com.platform1.discount.migration`): a command-line Spring Boot app,
  `java -jar migration-toolkit/target/migration-toolkit-0.1.0-SNAPSHOT.jar <command> --spring.profiles.active=local`.
  The only command so far is `seed`: `SyntheticPopulation` (Zipf s = 1.0, ID permutation, hashed randomness;
  `rankOf` inverts `userId`) and `EntitlementSeeder` (COPY, one transaction, refuse or `--seed.replace=true`).
- Failsafe and JaCoCo are configured in the parent POM's `pluginManagement`. Each module sets its own floor:
  discount-service 93% / 78%, migration-toolkit 94% / 95%.
- Final `mvn -B clean verify` at fdd1cde (2026-11-30 14:22 IST): discount-service 175 unit + 90 integration
  (94.62% / 81.82%), migration-toolkit 16 + 10 (95.20% / 97.37%), 18 Python tests OK.
- Local stack (`infra-*` containers: postgres, redis, kafka, prometheus, grafana) is running. PostgreSQL holds
  5,000,000 `usr-*` users (entitlements + known_users, seeded with `--seed.as-of=2026-11-30T00:00:00Z`, then
  `VACUUM FULL`) and the 599,962 Phase 8 `lt-*` rows. Keep the volume: never `down -v` without asking.
- Inputs for the next phases, recorded in the HANDBOOK open issues: the upsert shares a transaction with the
  `processed_events` insert (Phase 4); the collation is en_US.utf8, so page with the database's own ordering (Phase 3);
  the tier thresholds are duplicated in `seed/Tiers` (Phase 4 cross-check).
- The plan's narrative also asks for a proof-of-concept benchmark of two or three candidate stores, written up as a
  decision. It is not done yet. Decide in Phase 2 whether it goes there.
- The user's own uncommitted change to `.vscode/settings.json` was left alone.

**Next action:** wait for "go". Then read Initiative 2 Phase 2 in `docs/PLAN.md`, add `## Initiative 2, Phase 2`
with a `> WORK IN PROGRESS` marker to the HANDBOOK, and follow the loop: announce, build, test, commit. ScyllaDB in
Docker needs memory: give it `--memory` and `--smp 1`, and watch the 16 GB of RAM.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
```
Load runs: Low Power Mode off, infra/ committed, no Maven running, and long runs in the background.
