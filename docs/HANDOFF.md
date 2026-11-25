# Handoff

**Status (2026-11-25, after commit db27a0d):** Initiative 1, Phases 1-6 done. **Phase 7 "Rollout machinery":
steps 1-5 built; step 6 (adversarial review) done and its fixes committed; remaining: re-run the rehearsal, full
suite, step 7 (docs), stop.** Paused because the laptop was at 4% battery and slept mid-rehearsal.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Initiative 1 (discount service), then 2, 3a, 4.

**Where things live.** Scope `docs/PLAN.md`; rules `CLAUDE.md`; everything learned in `docs/HANDBOOK.md` (the Phase 7
section is still a `> WORK IN PROGRESS` block with every note, error and measurement: read it first); raw data in
`docs/data/` (Phase 7 so far: `phase-7-rollout-rehearsal-2026-11-24.csv`, run 2 of the pre-review code).

**Review (workflow `wf_484d0fa9-856`, 23 findings: 17 confirmed, 6 refuted) and fixes:**
- dc2983f shadow: mismatch = entitlement disagreement even if this page's prices agree (price = invariant only);
  `cause=definition|unexpected` via `LegacyEntitlementReader.read` (same history under ADR 0001); 5 series
  pre-registered; comparisons counted after mismatches.
- 5f9b1b5 legacy: bulkhead `legacy.order-service.max-concurrent` 50 (`outcome=rejected`), URL validated at startup,
  any client error = timed 503, startup WARN if unconfigured, correlation ID sent, Boot `RestClient.Builder`
  (`http.client.requests`), HTTP/1.1. `LegacyBulkheadIT` + before/after (in the WIP block).
- 3c1df3b flags: `feature.flags.age`, `feature.flags.rollout.pct{flag}`, `feature.flags.shadow{flag}`; load never
  throws (last loaded, else fallbacks; 1 attempt per interval); change log; V7 `updated_at` trigger; kill-switch delay
  documented as not a hard bound.
- db27a0d tests: real salt tests; rehearsal observes the served split, predicts by cause, 5 kill-switch offsets.
- Refuted (record in the handbook): rollout-validity-4 (rehearsal circularity), rollout-validity-6 (invalidate during
  outage; now fixed anyway), prod-docs-5 (served split; now observed anyway), code-concurrency-3 (exposure order),
  -4 (cold load Javadoc), -6 (Retry-After / per-request WARN). Details: the workflow journal under
  `~/.claude/projects/.../subagents/workflows/wf_484d0fa9-856/journal.jsonl`.

**Next actions, in order:**
1. On mains power: `caffeinate -i mvn -B verify -pl discount-service -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false
   -Dit.test=RolloutRehearsalExperiment` (log to a file). Copy `discount-service/target/experiments/rollout-rehearsal.csv`
   to `docs/data/phase-7-rollout-rehearsal-2026-11-25.csv`. Check: observed split matches the prediction, mismatches
   equal predicted per cause, kill-switch delay vs offset.
2. Full `mvn -B verify` + Python tests; record counts.
3. Step 7: replace the WIP block with the full Phase 7 section (fixed subheadings). Must include: decisions (no new
   dependency; V6 seeded at 100% and why; fallback = current path; no retries; bulkhead; shadow only for
   legacy-served users; async bounded shadow; entitlement-level mismatch + cause; eager counters; flag key as salt;
   legacy definition differs on purpose; missing order service = 503 not startup failure); run-1 figures marked
   [UNVERIFIED] (CSV not kept) and "198 s" replaced by measured values; "differs from production" (no admin API or
   audit of who/why, no reverse shadow during canary, no automatic canary analysis/rollback, kill switch needs
   PostgreSQL and is not a hard bound, shadow compares only successful legacy answers, shadow warms Redis so canary
   latency is warm-cache, simulated dependency, client-side latency on loopback, no circuit breaker (bulkhead only),
   `cause=unexpected` includes consumer lag). Update Start here (architecture, status table, a local rollout demo
   actually run), Glossary (feature flag, kill switch, canary, shadow traffic, read timeout, bulkhead), Open issues.
   Commit, overwrite this file, STOP with a 3-5 line report.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify
python3 -m unittest discover -s discount-service/analysis -v
```
