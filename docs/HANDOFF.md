# Handoff

**Status (2026-11-27, after commit bf3ec66):** Initiative 1 is complete. Phases 1-8 are done, and the Initiative 1
retrospective is written (end of the Phase 8 section in `docs/HANDBOOK.md`). **Waiting for the user's "go" before
Initiative 2** ("Zero-Downtime Datastore and Cache Migration"). Do not start it without that.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. The order is Initiative 1 (done), then 2, then 3a, then 4. Ask before the stretch
modules 3b and 3c.

**Where things live.**
- Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`.
- Everything learned: `docs/HANDBOOK.md` (Start here, one section per phase, Glossary, Open issues).
- Raw data: `docs/data/`. Phase 8 files are `phase-8-*`: the ramps, the fixes at 2,000/s, capacity, the stall CSV
  and timelines, and the probe sessions (three of them TRANSCRIBED, as labelled).

**State at the end of Phase 8.**
- Tests: `mvn -B clean verify` at d57c26a passed 173 unit + 89 integration tests, 0 failures, in 1:11 min. JaCoCo:
  94.46% lines, 81.55% branches (the floor is 0.93 / 0.78). Python: 18 tests OK.
- Load harness: `infra/load/{run.sh, ab.sh, aggregate.py, server_stats.py, ramp_steps.py, probe.sh, StallProbe.java,
  stall_timeline.py, freeze_recovery.py, seed.sql, reset.sql}` and `infra/k6/`. "Run a load test" in Start here has
  the commands.
- Results: fix 1 (one-pass validation) and fix 2 (rules plan) took CPU per request from 0.211 to 0.132 ms. The most
  throughput served on one core rose from about 4,600-4,800/s to at least 5,800-6,000/s. Fix 3 (a Tomcat thread cap)
  was measured and not kept.
- Open: the tail stalls (a metastable overload, trigger [UNVERIFIED]); CI never ran on GitHub (no remote,
  [UNVERIFIED]); the fresh-volume migrate path in run.sh was never run. All of these are in Open issues.
- Local stack: the Compose `load` profile is probably still running, with 1,000,000 synthetic users seeded. Stop it
  with `docker compose -f infra/docker-compose.yml --profile load down` (keep the volume, without `-v`, unless
  starting clean).

**Next action:** wait for "go". Then start Initiative 2, Phase 1 from `docs/PLAN.md`:
1. Read Initiative 2 in full, including its "What you can defend" and "Where it differs from production".
2. Add a `## Initiative 2, Phase 1` section with a `> WORK IN PROGRESS` marker in HANDBOOK.md.
3. Follow the loop: announce, build, test, commit.

Watch the 16 GB RAM: start only the stores a phase needs (see Open issues).

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
```
Load runs: Low Power Mode off (`pmset -g | grep lowpower` = 0), infra/ committed, no Maven running, and long runs
started in the background (the tool timeout is 10 min).
