# Handoff

**Status (2026-11-25, after commit 87cd7e1):** Initiative 1, Phases 1-7 done. Phase 7 "Rollout machinery" is
complete and documented. **Waiting for the user to say "go" before starting Phase 8 "Load testing and tuning".**

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Initiative 1 (discount service), then 2, 3a, 4.

**Where things live.** Scope `docs/PLAN.md`; rules `CLAUDE.md`; everything learned in `docs/HANDBOOK.md` (Start here,
one section per finished phase, Glossary, Open issues); raw data in `docs/data/` (Phase 7:
`phase-7-rollout-rehearsal-2026-11-25.csv` for the reviewed code, `-2026-11-24.csv` for the pre-review code).

**Last verified:** `mvn -B verify` 166 unit + 88 integration, 0 failures, 1:19 min (2026-11-25 23:02 IST, Apple M4);
Python 18/18. The rehearsal ran clean in 208.9 s under `caffeinate -i`.

**Next actions, in order (after "go"):**
1. Read the Phase 8 entry in `docs/PLAN.md` and the open issues that name Phase 8 (latency budget [TBD] in Start here,
   evaluate latency cost of experiments [TBD] in Phase 6, k6 not installed: `brew install k6`, no Prometheus/Grafana
   in Compose, no CI/Dockerfile/coverage floor).
2. Start the Phase 8 section in `docs/HANDBOOK.md` as a `> WORK IN PROGRESS` block, and record errors in it as they happen.
3. Build the `infra/` pieces when first needed (k6 scripts, Prometheus, Grafana), and justify each in the decisions table.

**Practical notes.**
- Run long experiments under `caffeinate -i`: the laptop slept mid-run on battery once (Phase 7 errors table).
- In zsh, do not keep a command in a variable and run `$C`; write it out (Phase 7 errors table).
- The local stack was stopped with `down` (data kept); the flag is back at its seed (100%, shadow off).

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify
python3 -m unittest discover -s discount-service/analysis -v
```
