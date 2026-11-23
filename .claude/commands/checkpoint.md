---
description: Write a checkpoint (step | phase | initiative | session) from real git/test output into docs/checkpoints/
argument-hint: step | phase | initiative | session
allowed-tools: Bash(git status *) Bash(git log *)
disable-model-invocation: false
---

# Checkpoint: level = `$ARGUMENTS`

If the level is not exactly one of `step`, `phase`, `initiative`, `session`, stop and ask which one.

## Snapshot injected at invocation (real output)
- git status: !`git status --short --branch`
- recent commits: !`git log --format='%h %ad %s' --date=short -25`

## 0. Rules for every level
- Sources are **only**: `docs/checkpoints/LIVE-LOG.md`, git (log/show/diff), and commands run now. Never from memory.
- Real output only. Anything you cannot verify → `[UNVERIFIED]`. Anything not measured → `[TBD]`. Never soften a failure.
- Checkpoint content lives only in `docs/checkpoints/`.
- Append a `[DECISION]`/`[MEASUREMENT]` line to LIVE-LOG.md for anything new discovered while checkpointing.

## 1. Gather facts (always, before writing)
Run and keep the output:
1. `git status --short`
2. `git log --format='%h %ad %s' --date=iso <range>`: the range is the period this checkpoint covers (since the previous
   checkpoint commit of the same level; find it with `git log --grep='docs(checkpoint): <level>' -1`).
3. `git diff --stat <range>`
4. `docker ps --format '{{.Names}} {{.Image}} {{.Status}}' || true`
5. Tests (always `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`; log full output to the scratchpad and grep it,
   never pipe mvn into `head`):
   - step: only the tests relevant to the step's changes (`-Dtest=... -Dit.test=... -Dsurefire.failIfNoSpecifiedTests=false`).
   - phase / initiative: the full module suite, `mvn -B verify`.
   - session: `mvn -B verify`.
6. Read LIVE-LOG.md entries for the period.

## 2. Write the checkpoint for the level

Vocabulary (see the "How to read" section of `docs/checkpoints/INDEX.md`). Never mix these up:
- **Initiative** = one of the plan's big projects (I1..I4). **Phase** = a numbered part of an initiative (I1-P1..P8).
- **Step** = exactly one work commit inside a phase (or inside Setup / Housekeeping). Numbered globally in order: S01, S02, ...
- **Session** = one working sitting; it ends at its session checkpoint. Numbered globally: session 1, 2, ...
Every checkpoint file starts with a breadcrumb line and prev/next links, e.g.
`Session 1 › Initiative 1 › Phase 3 › Step S06 (2 of 3 in phase)` and `← S05 · S07 →`.

### step → `docs/checkpoints/steps/S<NN>-<scope>-<slug>.md` (scope = `setup`, `I<N>-P<M>`, or `housekeeping`; max ~40 lines)
What we did · Why (production reason) · Commit hash(es) · Files changed (from diff --stat) · Tests run (exact command)
and real result · Errors hit (link ERRORS.md rows) · Decisions / ADR names · Next step.

### phase → `docs/checkpoints/phases/I<N>-P<M>-<slug>.md` (list its steps S.. with links)
Summary · What was built · Decisions and alternatives (ADRs) · Errors and fixes · Dead ends · Failure-driven
experiments with before/after · Measurements (command, hardware, date, else [TBD]) · Test state (full suite output
totals) · Where it differs from production · Interview questions answered · Things to revisit.

### initiative → `docs/checkpoints/initiatives/I<N>-retrospective.md` (list its phases with links)
Architecture as built vs the plan (deviations + ADRs) · All ADRs · Aggregated errors and lessons · Measurement table ·
Production gap · "What you can defend" list · Technical debt.

### session → `docs/checkpoints/sessions/session-<N>-<YYYY-MM-DD>.md` (N = next global session number; date = end date; list the steps covered)
Exactly these sections: 1 Summary · 2 Scope (start and end point) · 3 Chronological log with commit hashes ·
4 Decisions with alternatives and ADR names · 5 Errors and problems (verbatim message, trigger command, root cause, what
we tried including failures, the fix, how it was verified) · 6 Dead ends · 7 Failure-driven experiments ·
8 Measurements · 9 Current state (real test output, what runs, what is broken, uncommitted changes, debt) ·
10 Open questions and risks · 11 What I should revisit · 12 Exact next step with files.

Then write `docs/checkpoints/sessions/<same name>-continuation-prompt.md` and print it in ONE code block. It must contain:
project goal; location of `docs/PLAN.md`; the full working rules from CLAUDE.md repeated; done by Initiative and Phase;
the exact next step; key decisions and ADR names; how to run and test; open issues; the session log path; and the
instruction: "Read CLAUDE.md, PROGRESS.md, the session log and the relevant Initiative in docs/PLAN.md before doing
anything, then confirm your understanding in 5 lines before starting."

## 3. Finish (always)
1. In `docs/checkpoints/INDEX.md`: add the item to the ordered "Roadmap" (start → finish) and a row at the TOP of "All checkpoint files (newest first)".
2. Add new errors from the period to `docs/checkpoints/ERRORS.md` (date, verbatim error, trigger, root cause, fix, link to this checkpoint).
3. Update `PROGRESS.md`.
4. `git add docs/checkpoints PROGRESS.md && git commit -m "docs(checkpoint): <level> <name>"` (with the attribution trailer).
5. Show the user the resulting file and the commit hash (`git log -1 --format=%h`).
