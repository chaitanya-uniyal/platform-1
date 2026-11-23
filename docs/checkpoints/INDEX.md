# Checkpoints: start here

## How to read this
Four words, four different things. They never mean anything else.

| Word | What it is | Example | Where |
|------|-----------|---------|-------|
| **Initiative** | One of the plan's big projects | I1 = Discount Service | [initiatives/](initiatives/), one retrospective each, written when it finishes |
| **Phase** | A numbered part of an initiative, from the plan | I1-P3 = Storage and caching | [phases/](phases/), one file per finished phase |
| **Step** | Exactly one work commit. Numbered S01, S02, ... in the order they happened | S06 = Redis cache-aside | [steps/](steps/), one file per commit |
| **Session** | One working sitting. It ends at its session checkpoint | Session 1 = 2026-11-22 → 11-23 | [sessions/](sessions/): log + continuation prompt |

```
Plan:      Initiative ──contains──▶ Phase ──contains──▶ Step (= 1 commit)
Time:      Session ──covers──▶ a run of consecutive Steps (may cross phase boundaries)
Extra:     Setup and Housekeeping steps belong to no phase.
```
Every checkpoint file starts with a breadcrumb (e.g. `Session 1 › Initiative 1 › Phase 3 › Step S06`) and prev/next links.

Running records: [LIVE-LOG.md](LIVE-LOG.md) (append-only journal) · [ERRORS.md](ERRORS.md) (every error, verbatim).

## Roadmap: start → finish
**Start:** 2026-11-22, an empty repo containing only `docs/PLAN.md`.

### Session 1 · 2026-11-22 → 2026-11-23 · [session log](sessions/session-1-2026-11-23.md) · [continuation prompt](sessions/session-1-2026-11-23-continuation-prompt.md)

**Setup** (before Initiative 1)
- [S01](steps/S01-setup-plan-and-rules.md) Plan, rules, progress tracker · `e3e51e8`
- [S02](steps/S02-setup-maven-skeleton.md) Maven multi-module skeleton · `162dcda` · tests 1/0

**Initiative 1: Discount Service** (5 of 8 phases done; the initiative retrospective is written when all 8 are done)
- Phase 1 · [I1-P1 Domain model](phases/I1-P1-domain-model.md) ✅
  - [S03](steps/S03-I1-P1-domain-model.md) First-order semantics, snapshot events · `8fee0e0` · tests 23/0
- Phase 2 · [I1-P2 Core read API](phases/I1-P2-core-read-api.md) ✅
  - [S04](steps/S04-I1-P2-read-api.md) Evaluate endpoint, rules engine · `f5b107f` · tests 53/0
- Phase 3 · [I1-P3 Storage and caching](phases/I1-P3-storage-and-caching.md) ✅
  - [S05](steps/S05-I1-P3-postgres-flyway.md) PostgreSQL, Flyway, repositories · `ce781ef` · tests 53/0 + IT 8/0
  - [S06](steps/S06-I1-P3-redis-cache-aside.md) Redis cache-aside; stampede 32 → 1 · `434a9f8` · tests 59/0 + IT 13/0
  - [S07](steps/S07-I1-P3-rule-cache-io-budget.md) JVM rule cache, I/O budget · `6602a44` · tests 62/0 + IT 15/0
- Phase 4 · [I1-P4 Kafka write path](phases/I1-P4-kafka-write-path.md) ✅
  - [S08](steps/S08-I1-P4-kafka-consumer.md) Idempotent consumer, retry, DLT · `d709b61` · tests 64/0 + IT 21/0
- Phase 5 · [I1-P5 Budgets and redemption](phases/I1-P5-budgets-and-redemption.md) ✅ (Session 2)
  - [S11](steps/S11-I1-P5-sql-ledger.md) Option A SQL ledger; naive race: 400 accepted on a budget of 100 → Option A exactly 100 · `dfdbcec` · IT 7/0
  - [S12](steps/S12-I1-P5-redis-ledger.md) Option B Redis Lua ledger; shared contract; load-once guard removed → 112/83/77 accepted on a budget of 50 · `fe80e7d` · IT 8/0 + 11/0
  - [S13](steps/S13-I1-P5-idempotent-redemptions.md) Idempotent redemptions + API; 20 concurrent same-key → 1 spend · `6172bb1` · IT 12/0, unit 5/0
  - [S14](steps/S14-I1-P5-throughput-experiment.md) A vs B measured: ledger 1.7-2.1k vs 10-17k ops/s; end to end 0.6-1.2k vs 2.7-3.7k · `353cbe8`
  - [S15](steps/S15-I1-P5-review-fixes.md) Review fixes: same-key twins 9-15/16 wrongly rejected → 0; Redis release 13.00 → 9.00 · `4d922ac` · unit 71/0, IT 60/0
- Phase 6 · Experimentation ⏸ waits for the user's "go" (will start at S16)
- Phases 7-8 · not started

**Housekeeping**
- [S09](steps/S09-housekeeping-handoff-progress.md) Progress update for handoff · `0b76c86`
- [S10](steps/S10-housekeeping-checkpoint-system.md) Checkpoint system · `468678a`

**Finish of Session 1:** the backfill checkpoint commit; full suite 64/0 unit + 21/0 IT (2026-11-23 23:19 IST).

### Session 2 · 2026-11-23 → (in progress)
Steps S11 onward. See Initiative 1 › Phase 5 above.

Initiatives 2, 3a, 4: not started. 3b, 3c are stretch modules and need the user's go-ahead.

## All checkpoint files (newest first)
| Written | Level | Name | File | Commits covered |
|---------|-------|------|------|-----------------|
| 2026-11-24 | phase | I1-P5 Budgets and redemption | [phases/I1-P5-budgets-and-redemption.md](phases/I1-P5-budgets-and-redemption.md) | dfdbcec … 0463fad |
| 2026-11-24 | step | S15 Review fixes | [steps/S15-I1-P5-review-fixes.md](steps/S15-I1-P5-review-fixes.md) | 4d922ac |
| 2026-11-23 | step | S14 Throughput experiment | [steps/S14-I1-P5-throughput-experiment.md](steps/S14-I1-P5-throughput-experiment.md) | 353cbe8 |
| 2026-11-23 | step | S13 Idempotent redemptions | [steps/S13-I1-P5-idempotent-redemptions.md](steps/S13-I1-P5-idempotent-redemptions.md) | 6172bb1 |
| 2026-11-23 | step | S12 Redis ledger | [steps/S12-I1-P5-redis-ledger.md](steps/S12-I1-P5-redis-ledger.md) | fe80e7d |
| 2026-11-23 | step | S11 SQL ledger + naive race | [steps/S11-I1-P5-sql-ledger.md](steps/S11-I1-P5-sql-ledger.md) | dfdbcec |
| 2026-11-23 | session | Session 1 | [sessions/session-1-2026-11-23.md](sessions/session-1-2026-11-23.md) | e3e51e8 … 468678a |
| 2026-11-23 | phase | I1-P4 Kafka write path | [phases/I1-P4-kafka-write-path.md](phases/I1-P4-kafka-write-path.md) | d709b61 |
| 2026-11-23 | phase | I1-P3 Storage and caching | [phases/I1-P3-storage-and-caching.md](phases/I1-P3-storage-and-caching.md) | ce781ef, 434a9f8, 6602a44 |
| 2026-11-23 | phase | I1-P2 Core read API | [phases/I1-P2-core-read-api.md](phases/I1-P2-core-read-api.md) | f5b107f |
| 2026-11-23 | phase | I1-P1 Domain model | [phases/I1-P1-domain-model.md](phases/I1-P1-domain-model.md) | 8fee0e0 |
| 2026-11-23 | step | S10 Checkpoint system | [steps/S10-housekeeping-checkpoint-system.md](steps/S10-housekeeping-checkpoint-system.md) | 468678a |
| 2026-11-23 | step | S09 Handoff progress | [steps/S09-housekeeping-handoff-progress.md](steps/S09-housekeeping-handoff-progress.md) | 0b76c86 |
| 2026-11-23 | step | S08 Kafka consumer | [steps/S08-I1-P4-kafka-consumer.md](steps/S08-I1-P4-kafka-consumer.md) | d709b61 |
| 2026-11-23 | step | S07 Rule cache, I/O budget | [steps/S07-I1-P3-rule-cache-io-budget.md](steps/S07-I1-P3-rule-cache-io-budget.md) | 6602a44 |
| 2026-11-23 | step | S06 Redis cache-aside | [steps/S06-I1-P3-redis-cache-aside.md](steps/S06-I1-P3-redis-cache-aside.md) | 434a9f8 |
| 2026-11-23 | step | S05 Postgres, Flyway | [steps/S05-I1-P3-postgres-flyway.md](steps/S05-I1-P3-postgres-flyway.md) | ce781ef |
| 2026-11-23 | step | S04 Read API | [steps/S04-I1-P2-read-api.md](steps/S04-I1-P2-read-api.md) | f5b107f |
| 2026-11-23 | step | S03 Domain model | [steps/S03-I1-P1-domain-model.md](steps/S03-I1-P1-domain-model.md) | 8fee0e0 |
| 2026-11-23 | step | S02 Maven skeleton | [steps/S02-setup-maven-skeleton.md](steps/S02-setup-maven-skeleton.md) | 162dcda |
| 2026-11-23 | step | S01 Plan and rules | [steps/S01-setup-plan-and-rules.md](steps/S01-setup-plan-and-rules.md) | e3e51e8 |

Note: S01-S09 and I1-P1..P4 were written after the fact (2026-11-23), from git, the LIVE-LOG's [RECONSTRUCTED]
section, and test suites re-run at each historical commit. From S11 on, checkpoints are written right after each commit.
