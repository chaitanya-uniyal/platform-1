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
