# Live log (append-only)

Rules: short dated bullets, appended as events happen. Never rewrite old entries; correct with a new entry.
Tags: [ERROR] [FAILED-ATTEMPT] [DEAD-END] [WRONG-ASSUMPTION] [DECISION] [FINDING] [MEASUREMENT].
Checkpoints are compiled from this log plus git.

## Before the log existed: [RECONSTRUCTED]
The log did not exist yet. The entries below were reconstructed on 2026-11-23 from git history and this session's
transcript (tool output still visible to the assistant). They are not contemporaneous.

- 2026-11-22 [FINDING] `java -version` → openjdk 17.0.17; `/usr/libexec/java_home -V` also lists JDK 21.0.8. Gradle, k6 absent. Docker 29.9.3, Maven 3.9.12.
- 2026-11-22 [DECISION] Maven multi-module, Spring Boot 3.5.16 (not 4.2.0), package-by-feature (user approved). ADR 0002.
- 2026-11-22 [MEASUREMENT] none (skeleton only). `mvn -B verify` → `Tests run: 1, Failures: 0`, BUILD SUCCESS on JDK 21.0.8.
- 2026-11-23 [DECISION] Working mode changed to autonomous lead engineer (user instruction). CLAUDE.md rewritten.
- 2026-11-23 [DECISION] Snapshot order events (countableOrderCount + version) instead of deltas. ADR 0001.
- 2026-11-23 [ERROR] Phase 2 test compile: helper `post(String)` shadowed static `MockMvcRequestBuilders.post`. First sed fix incomplete.
- 2026-11-23 [WRONG-ASSUMPTION] PricingTest expected 0.03 for 0.05 at 50%; correct final is 0.02 (discount 0.025 rounds up to 0.03).
- 2026-11-23 [ERROR] `/actuator/prometheus` 404 in MockMvc test; metrics export is off in tests by default; fixed with `@AutoConfigureObservability`.
- 2026-11-23 [ERROR] `java -jar` used Java 17 from PATH → UnsupportedClassVersionError; use `$JAVA_HOME/bin/java`.
- 2026-11-23 [WRONG-ASSUMPTION] `*IT` classes were silently not run (Surefire only runs `*Test`); added Failsafe.
- 2026-11-23 [MEASUREMENT] Stampede experiment, `EntitlementCacheIT#concurrentColdMissesForOneKeyLoadFromTheDatabaseOnce`, Apple Silicon 16 GB, Docker Desktop: single-flight bypassed → `find` called 32 times; with single-flight → 1. (Count, not latency.)
- 2026-11-23 [ERROR] `CachedRuleCatalog` had 2 constructors → "No default constructor found"; added `@Autowired`.
- 2026-11-23 [WRONG-ASSUMPTION] Caffeine refresh with inline executor returns the new value on the triggering read; test rewritten with a queued executor.
- 2026-11-23 [ERROR] `@RetryableTopic.attemptsExpression` does not exist; use `attempts` (String, accepts placeholders).
- 2026-11-23 [DEAD-END] Piping `mvn verify` through `grep | head -30` truncated output and backgrounded the command; switched to logging to a file.
- 2026-11-23 [ERROR] apache/kafka:3.9.0 fails under Testcontainers 1.21.4 (advertised.listeners 0.0.0.0). Probed standalone; 3.8.1 works. Exact mechanism [UNVERIFIED].
- 2026-11-23 [ERROR] DLT test consumer used `spring.kafka.bootstrap-servers` (unset under @ServiceConnection) → polled no broker.
- 2026-11-23 [WRONG-ASSUMPTION] DLT header is `kafka_exception-message`, not `kafka_dlt-exception-message`.
- 2026-11-23 [MEASUREMENT] `mvn -B verify` at d709b61 → 64 unit + 21 IT, 0 failures.

## 2026-11-23: checkpoint system setup
- 2026-11-23 [FINDING] Claude Code docs (code.claude.com/docs/en/slash-commands): custom commands merged into skills; `.claude/commands/*.md` still works. `$ARGUMENTS` = all args; `$0` is the FIRST arg (`$1` is the second). Inline `` !`cmd` `` output is injected; non-zero exit aborts the command; needs allow rules (`allowed-tools`).
- 2026-11-23 [FINDING] Hooks docs: PostToolUse cannot block; plain stdout on exit 0 is NOT shown to Claude. Use JSON `hookSpecificOutput.additionalContext`. `if: "Bash(git commit *)"` filters by command but is best-effort.
- 2026-11-23 [DECISION] Hook script re-checks `tool_input.command` with jq (since `if` is best-effort), skips `docs(checkpoint)` commits to prevent a reminder loop, always exits 0, timeout 5 s.
- 2026-11-23 [DECISION] `/checkpoint` command: inline-inject only `git status` and `git log` (cannot fail in this repo); docker and tests are run by Claude as instructed steps, so a stopped Docker cannot abort the command.
- 2026-11-23 [FINDING] Hook script simulated with 4 stdin payloads: normal commit → JSON reminder; `docs(checkpoint)` commit, `ls`, garbage → no output; all exit 0.
- 2026-11-23 [MEASUREMENT] Dry-run step checkpoint test: `mvn -B verify -Dtest=DiscountServiceApplicationTests -DskipITs -Dsurefire.failIfNoSpecifiedTests=false` at 0b76c86 → Tests run: 1, Failures: 0, BUILD SUCCESS, 12.3 s (Apple Silicon 16 GB, macOS 27.0.1, 2026-11-23 23:10 IST).
- 2026-11-23 [FINDING] Phases 1-4 have no step/phase checkpoints yet (system created after them).
- 2026-11-23 [DECISION] User asked to backfill checkpoints for everything so far, readable start-to-finish, with no step/phase/initiative/session confusion. Scheme: one step = one commit, numbered globally S01..S10 in order; phases named I<N>-P<M>; sessions = one per session checkpoint (a session ends at its checkpoint). Setup is not a phase (steps S01-S02 only).
- 2026-11-23 [DECISION] Test results for backfilled checkpoints come from re-running `mvn -B verify` at each historical commit in a temporary git worktree (162dcda, 8fee0e0, f5b107f, ce781ef, 434a9f8, 6602a44, d709b61), not from memory. Started 23:15 IST.
- 2026-11-23 [ERROR] `(eval):2: no such file or directory: steps/S01-setup-plan-and-rules.md` after `git rm` of the only file in steps/ (git removed the empty dir). Fix: mkdir -p steps.
- 2026-11-23 [MEASUREMENT] Historical re-runs (`mvn -B verify` in worktrees, Apple Silicon 16 GB, 23:15-23:18 IST): all 7 commits exit 0. Totals unit/IT: 162dcda 1/-, 8fee0e0 23/-, f5b107f 53/-, ce781ef 53/8, 434a9f8 59/13, 6602a44 62/15, d709b61 64/21; wall times 4,4,6,15,22,25,48 s.
- 2026-11-23 [MEASUREMENT] Session 1 checkpoint: `mvn -B verify` at 468678a + uncommitted checkpoint docs, 23:19 IST, Apple Silicon 16 GB → unit 64/0, IT 21/0, BUILD SUCCESS, 46.8 s.
- 2026-11-23 [DECISION] Added the step/phase/initiative/session vocabulary to CLAUDE.md and INDEX.md; checkpoint filenames: steps/S<NN>-<scope>-<slug>.md, phases/I<N>-P<M>-<slug>.md, initiatives/I<N>-retrospective.md, sessions/session-<N>-<date>.md.
- 2026-11-23 [FINDING] Initiative 1 retrospective not written: only 4 of 8 phases done (per rules, it is written when the initiative finishes).

## Session 2 · 2026-11-23 → · Initiative 1, Phase 5 (Budgets and redemption)
- 2026-11-23 [DECISION] User: S11 onward = I1-P5. Show the overspend with a naive read-then-write ledger first, then Option A (SQL) and Option B (Redis Lua). Phase checkpoint gets a "Defend it" section. Stop after the I1-P5 checkpoint.
- 2026-11-23 [DECISION] Ultracode on: implement inline (sequential, shared files); before the phase checkpoint run a multi-agent adversarial review workflow over the Phase 5 diff, then fix what it confirms.
- 2026-11-23 [DECISION] Step plan: S11 ledger port + naive (test-only) + Option A + V4 user_campaign_spend + race experiment; S12 Option B Redis Lua; S13 redemption service + idempotency keys + API; S14 A-vs-B throughput/consistency experiment + docs; review fixes as their own step if needed.
- 2026-11-23 [DECISION] Per-user cap atomicity needs a counter row per (user, campaign): new table `user_campaign_spend` (deviation from the plan's table list → ADR 0008). Rejected: SUM(redemptions) (racy without a lock, O(n)); SELECT ... FOR UPDATE on campaigns (serializes everything).
- 2026-11-23 [DECISION] Naive ledger lives in test sources only (it exists to demonstrate the bug, never shippable).
- 2026-11-23 [MEASUREMENT] `mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=SqlBudgetLedgerIT` → 7/0 incl. races (100 attempts/32 threads on 10.00 → 10 accepted; 40 same-user/16 threads on cap 3.00 → 3 accepted).
- 2026-11-23 23:29 IST [MEASUREMENT] BudgetRaceExperiment (`-Dit.test=BudgetRaceExperiment`), Apple Silicon 16 GB, Docker Desktop Postgres 16; budget 100.00, 400 attempts × 1.00, 32 threads, 5 runs. naive: accepted 400 every run, overspend 300.00, remaining left at 79.00/78.00/55.00/59.00/73.00 (lost updates hide the decrements). sql (Option A): accepted 100, overspend 0.00, remaining 0.00 every run; 163-254 ms per run.
- 2026-11-23 [FINDING] Naive overspend did not need any injected delay: 32 threads against local Postgres is enough. The CHECK (budget_remaining >= 0) never fired, because every value naive writes is >= 0.
- 2026-11-23 [FINDING] PostToolUse hook fired live after commit dfdbcec (reminder text received). Resolves the earlier [UNVERIFIED] about live firing.
- 2026-11-23 [DECISION] S12: Option B stores integer cents in a hash `budget:{c}` (remaining, cap) plus `budget:{c}:u:<user>`; hash tag keeps one cluster slot. State is loaded from `budget_total - SUM(redemptions)` and per-user SUMs by an atomic load-once script. Postgres `campaigns.budget_remaining` is not maintained in B mode (→ ADR 0009).
- 2026-11-23 [WRONG-ASSUMPTION] First draft of `invalidate` used `redis.keys(...)` (KEYS blocks Redis over the whole keyspace); replaced with SCAN before any test ran.
- 2026-11-23 [DECISION] Refactored the ledger tests into an abstract contract `BudgetLedgerContract` (8 scenarios) run by both SqlBudgetLedgerIT and RedisBudgetLedgerIT.
- 2026-11-23 [MEASUREMENT] `-Dit.test='*BudgetLedgerIT'` → SqlBudgetLedgerIT 8/0, RedisBudgetLedgerIT 11/0.
- 2026-11-23 [MEASUREMENT] Failure-driven check of the load-once guard: removed `EXISTS` guard from load.lua, ran `-Dit.test='RedisBudgetLedgerIT#concurrentFirstUseLoadsTheCampaignOnce'` 3 times (200 cold attempts × 1.00 on 50.00, 32 threads): "expected: 50 but was: 112" / 83 / 77. Guard restored.
- 2026-11-23 23:34 IST [MEASUREMENT] BudgetRaceExperiment, all three ledgers (same scenario: 100.00 budget, 400 × 1.00, 32 threads, 5 runs), Apple Silicon 16 GB, Docker Desktop, PG 16 + Redis 7 via Testcontainers: naive accepted 400 ×5, overspend 300.00, remaining 77/70/89/81/81; redis accepted 100 ×5, remaining 0.00, 338 (cold: script + load) then 27-36 ms; sql accepted 100 ×5, remaining 0.00, 137-189 ms. Not a throughput benchmark (that is S14).
- 2026-11-23 [DECISION] S13: RedemptionService runs ledger.reserve + redemption insert inside one TransactionTemplate. The SQL ledger joins it (duplicate key → rollback undoes the spend); the Redis ledger cannot, so a reservation is released on any failure after it (flag set after reserve). Rejections are not stored, so a retry after a rejection is re-evaluated (it can never double-spend). Header `Idempotency-Key`; 201 created / 200 replay (`Idempotent-Replayed: true`) / 409 same key, different payload / 422 rejected / 404 unknown campaign.
- 2026-11-23 [ERROR] `RedemptionControllerTest.missingOrMalformedKeyAndBadAmountsAre400:82 Status expected:<400> but was:<500>`; log: `jakarta.validation.ConstraintViolationException: redeem.key: must match "[A-Za-z0-9._:-]{8,128}"`. Trigger: `mvn -B verify -Dtest=RedemptionControllerTest -Dit.test=RedemptionServiceIT`. Root cause: class-level `@Validated` routes header validation through the AOP MethodValidationPostProcessor (ConstraintViolationException, unmapped → generic 500) instead of Spring MVC 6.1 built-in method validation (HandlerMethodValidationException → 400). Fix: remove `@Validated`; also map ConstraintViolationException → 400 in ApiExceptionHandler as a defence.
- 2026-11-23 [MEASUREMENT] After fix: `-Dtest=RedemptionControllerTest -Dit.test=RedemptionServiceIT` → 5/0 and 12/0 (6 scenarios × {sql, redis}; incl. 20 concurrent same-key → 1 Created + 19 Replayed, 1 row, one spend; 100 distinct keys on 10.00 → 10 rows summing 10.00).
- 2026-11-23 [DECISION] Not demonstrating "drop the UNIQUE constraint → duplicate spend" here: the plan schedules it as Initiative 4 scenario c (Duplicate discount).
- 2026-11-23 23:41 IST [MEASUREMENT] BudgetThroughputExperiment (`-Dit.test=BudgetThroughputExperiment`), Apple M4 10 cores 16 GB, Docker Desktop (8 GB), PG 16 + Redis 7 via Testcontainers, Hikari max 10. One hot SYNTHETIC campaign, 3000 ops × 1.00 per run, warm-up + 5 runs. Ranges: ledger sql 8t 1719-2073 ops/s p99 11.2-14.5 ms; 32t 1760-1820, p99 107-154. ledger redis 8t 10370-11521, p99 1.1-2.2; 32t 14644-17208, p99 5.7-13.6. service sql 8t 668-1184, p99 24.9-49.8; 32t 630-1143, p99 176-366. service redis 8t 3295-3455, p99 3.9-5.0; 32t 2660-3747, p99 80-146. 0 errors; conserved=true in all 40 runs. CSVs copied to docs/initiative-1/data/.
- 2026-11-23 [FINDING] SQL gains nothing from 8 → 32 threads (single hot row lock + 10-connection pool) while p99 grows ~10×. Service-mode SQL at 8 threads degraded run over run (1184 → 668 ops/s); cause [UNVERIFIED] (hypotheses: growing redemptions/user_campaign_spend indexes, autovacuum, Docker VM I/O).
