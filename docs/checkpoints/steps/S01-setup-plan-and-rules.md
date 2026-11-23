# S01 · Setup · Plan, rules and progress tracker

`Session 1 › Setup (before Initiative 1) › Step S01 (1 of 2 in Setup)` · next: [S02 →](S02-setup-maven-skeleton.md)
Written 2026-11-23 as a backfill from git + LIVE-LOG ([RECONSTRUCTED] section).

## What we did
- Read `docs/PLAN.md` end to end.
- Wrote the working rules in `CLAUDE.md` (the user's mentor-mode rules at the time) and the tracker `PROGRESS.md`.
- Checked the environment: default `java` = 17.0.17 but JDK 21.0.8 installed; Docker 29.9.3; Maven 3.9.12; no Gradle, no k6.

## Why
The plan is the scope contract; the rules file makes the working method survive across chats.

## Commit
`e3e51e8` (2026-11-22 23:51) Add project plan, working rules and progress tracker. 4 files, +573.

## Files changed
`.gitignore`, `CLAUDE.md`, `PROGRESS.md`, `docs/PLAN.md`

## Tests
None. This commit has no code.

## Errors hit
None.

## Decisions
- Make one initial commit (plan + rules) before any code (user approved).
- JDK 21 is selected per shell with `JAVA_HOME`, rather than changing the system default.

## Next
[S02](S02-setup-maven-skeleton.md): Maven skeleton.
