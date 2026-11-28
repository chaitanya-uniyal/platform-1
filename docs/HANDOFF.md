# Handoff

**Status (2026-11-28):** Initiative 1 is complete and audited. **Waiting for the user's "go" before Initiative 2**
("Zero-Downtime Datastore and Cache Migration"). Do not start it without that.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. The order is Initiative 1 (done), then 2, then 3a, then 4. Ask before the stretch
modules 3b and 3c.

**Where things live.**
- Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`.
- Everything learned: `docs/HANDBOOK.md`, with the "Initiative 1 completion audit" section (the traceability matrix,
  the [UNVERIFIED] items settled, the gaps closed) just before the Glossary.
- Raw data: `docs/data/`.
- Study book: `docs/initiative-1-notes/initiative-1-study-notes.pdf`. `docs/initiative-1-notes/build.sh` rebuilds it
  (python3, Google Chrome, swift; no installs) and checks every cited identifier. To refresh the API, Kafka and Redis
  samples, run `docs/initiative-1-notes/source/capture_samples.sh <app-image>` (Docker, disposable stack).
- Interview guide: `docs/initiative-1-interview-guide/initiative-1-interview-guide.pdf` (54 pages, no code names, a 15-day
  plan). `docs/initiative-1-interview-guide/build.sh` rebuilds it and runs its checker (no identifiers; every number
  traceable to the study book, the HANDBOOK or docs/data).

**State.**
- Final `mvn -B clean verify` at 1f93161 (2026-11-28): 175 unit + 90 integration tests, 0 failures; 94.62% lines, 81.82%
  branches; 18 Python tests OK.
- Audit: 67 of 72 plan requirements VERIFIED, 5 PARTIAL. The PARTIAL items are out of scope or unprovable here: event
  keying belongs to the external producer, canary dashboards, alerts and runbook (Initiative 4), the design was not
  reviewed before code, CI on GitHub (no remote).
- Open: the tail-stall trigger is [UNVERIFIED]. The extra CPU is in request threads; Redis timeouts and
  deoptimisation amplify a freeze. The settling experiment is written in the audit section.
- New harness tools: `infra/load/fresh_volume_check.sh` (disposable p1fresh stack), `infra/load/jfr_cpu.py`; run.sh
  keeps `/tmp/app.jfr` when a run asks for JFR.
- The user's own uncommitted change to `.vscode/settings.json` was left alone.
- Local stack: the Compose `load` profile may still be running (1,000,000 synthetic users). Stop it with
  `docker compose -f infra/docker-compose.yml --profile load down`, without `-v`.

**Next action:** wait for "go". Then read Initiative 2 in `docs/PLAN.md`, add `## Initiative 2, Phase 1` with a
`> WORK IN PROGRESS` marker to the HANDBOOK, and follow the loop: announce, build, test, commit. Watch the 16 GB RAM.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
```
Load runs: Low Power Mode off, infra/ committed, no Maven running, and long runs in the background.
