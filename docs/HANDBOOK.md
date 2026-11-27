# Promotions Platform: Handbook

The one place to learn this project. The scope comes from [PLAN.md](PLAN.md). Everything here describes what was
actually built and run in this repo. A number with no command and date next to it is a bug in this document. Anything
that could not be checked is marked [UNVERIFIED], and anything not measured is marked [TBD].

---

## Start here

**What this is.** A marketplace discount service, built in the order a real one evolves. It answers "what discount
does this user get on these 40 products?" on every page view (the plan's latency budget is tens of milliseconds; not
measured yet, [TBD] in Phase 8). It spends campaign budgets without overspending: guaranteed by the default SQL ledger,
while the optional Redis ledger has one known window (see Open issues). It is a learning project: one laptop, synthetic data, failures introduced on purpose and then fixed.

**Architecture (Initiative 1 as built)**
```
catalog/page view ──POST /v1/discounts/evaluate──► discount-service ──► rules engine (rules cached in the JVM)
                                                        ├── experiment: murmur3(user|experiment) mod 100 → variant
                                                        │     → rule overrides; exposure → async, deduped ──► exposure_log
                                                        │
                                                        ├── route: feature_flags (cached 5 s): murmur3(user|flag) < rollout_pct ?
                                   entitlement lookup ──┤     yes ─► precomputed: Redis (cache-aside) ──miss──► PostgreSQL (source of truth)
                                                        │     no  ─► legacy: order service (SIMULATED, slow; 200/500 ms timeouts, bulkhead 50)
                                                        │            └─ shadow on: precomputed in the background ─► discount_shadow_mismatch_total{reason,cause}
                                                        │
client checkout ──POST /v1/redemptions (Idempotency-Key)┴──► one transaction: INSERT redemption (claims the key),
                                                             then budget ledger: SQL (default) or Redis Lua
Kafka orders.placed ──► idempotent consumer ──► PostgreSQL entitlements ──► evict the Redis key
        ├── retryable failure (e.g. user not known yet) ──► orders.placed.retry ──► ... ──► orders.placed.dlt
        └── invalid payload (poison pill) ──────────────────────────────────────────────► orders.placed.dlt
Prometheus metrics at /actuator/prometheus; health at /actuator/health/{liveness,readiness}
Rollout: UPDATE feature_flags (rollout_pct, shadow) → every instance within about 5 s; rollout_pct = 0 is the kill switch
analysis/ab_analysis.py: exposures + orders (CSV) ──► SRM check ──► two-proportion z-test
```

**Run and test.** Environment: macOS 27.0.1, JDK 21.0.8, Maven 3.9.12, Docker 29.9.3 with Compose v5.7.1. The default
`java` on this machine is openjdk 17.0.17, so always select 21 first.
```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify                                   # unit tests (Surefire: everything not named *IT) + integration tests (Failsafe: *IT, need Docker)

docker compose -f infra/docker-compose.yml up -d   # postgres 16, redis 7, kafka 3.8.1 for running locally
mvn -B -q package -DskipTests
$JAVA_HOME/bin/java -jar discount-service/target/discount-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

curl -s -X POST localhost:8080/v1/discounts/evaluate -H 'Content-Type: application/json' \
  -d '{"userId":"u1","items":[{"productId":"p1","listPrice":19.99},{"productId":"promo-sku-1","listPrice":100.00}]}'
docker compose -f infra/docker-compose.yml exec -T postgres psql -U discount -d discount \
  -c "INSERT INTO campaigns VALUES ('demo-campaign', 100.00, 100.00, 5.00, 'ACTIVE') ON CONFLICT DO NOTHING;"
curl -s -X POST localhost:8080/v1/redemptions -H 'Idempotency-Key: demo-order-0001' \
  -H 'Content-Type: application/json' -d '{"userId":"u1","campaignId":"demo-campaign","amount":2.50}'
docker compose -f infra/docker-compose.yml down -v     # stop and wipe local data
```
Checked on 2026-11-24 on a fresh stack: evaluate returned 15.99 and 70.00, the first redeem returned 201, and repeating it returned 200
with `Idempotent-Replayed: true`. The data persists across `down` (without `-v`). A second run on old data returned 18.99, because u1 had
meanwhile become a BRONZE buyer through a Kafka event, and the redeem returned 200 (replay). Use a new key, or `down -v`, to start clean.
Run an A/B test locally (checked 2026-11-24 on the same stack: demo-a got `treatment` and 25%, demo-b/c/d got
`control` and 20%, 4 rows in `exposure_log`; an independent Python Murmur3 gave the same buckets, 82 / 45 / 34 / 38):
```bash
docker compose -f infra/docker-compose.yml exec -T postgres psql -U discount -d discount -c "INSERT INTO experiments VALUES ('first-order-pct', 'first order 20 vs 25', '[{\"name\":\"control\",\"weight\":50},{\"name\":\"treatment\",\"weight\":50,\"overrides\":{\"first-order-default\":{\"percent\":25}}}]', 100, 'RUNNING') ON CONFLICT DO NOTHING;"
curl -s -X POST localhost:8080/v1/discounts/evaluate -H 'Content-Type: application/json' \
  -d '{"userId":"demo-a","items":[{"productId":"p1","listPrice":100.00}]}'   # ..."experiment":{"experimentId":"first-order-pct","variant":"treatment"}
```
A running app picks up a new or stopped experiment within `experiments.refresh-after` (30 s).

Rehearse a rollout locally. The `local` profile starts the SIMULATED order service on port 8090. Checked on
2026-11-25 on the same stack:
- At 0% with shadow on, the second request was served by legacy (BRONZE, 5%, 146 ms), and
  `discount_shadow_mismatch_total{cause="definition",reason="first_order"}` went to 1.
- The first request after the change was still served by precomputed (20%), because it triggered the flag reload.
- Back at 100%, precomputed served again 0.29 s after the UPDATE.
```bash
curl -s -X PUT localhost:8090/users/demo-r/orders -H 'Content-Type: application/json' \
  -d '{"userId":"demo-r","orders":[{"orderId":"o1","status":"CANCELLED","linkedToAccount":true}]}'   # 204
docker compose -f infra/docker-compose.yml exec -T postgres psql -U discount -d discount \
  -c "UPDATE feature_flags SET rollout_pct = 0, shadow = true WHERE flag_key = 'precomputed-read-path';"
sleep 6   # flags are cached for 5 s per instance
curl -s -X POST localhost:8080/v1/discounts/evaluate -H 'Content-Type: application/json' \
  -d '{"userId":"demo-r","items":[{"productId":"p1","listPrice":100.00}]}'   # run twice: legacy says "repeat tier BRONZE"
curl -s localhost:8080/actuator/prometheus | grep -E '^discount_shadow_mismatch_total|^feature_flags_'
docker compose -f infra/docker-compose.yml exec -T postgres psql -U discount -d discount \
  -c "UPDATE feature_flags SET rollout_pct = 100, shadow = false WHERE flag_key = 'precomputed-read-path';"   # back to the seed
```

Experiments (not part of `mvn verify`; they measure, they do not assert), each run with
`mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=<name>` from `discount-service/`:
`BudgetRaceExperiment`, `BudgetThroughputExperiment`, `BucketingExperiment`, `ConversionSimulationExperiment`
(add `-Dsim.scenario=aa|ab|ab-broken`; it prints the `python3 analysis/ab_analysis.py ...` command to run next), and
`RolloutRehearsalExperiment` (about 3.5 min; run it under `caffeinate -i` so the laptop cannot sleep).
Analysis tests: `python3 -m unittest discover -s discount-service/analysis -v`.

**Status** (last verified 2026-11-25 23:02 IST, `mvn -B verify`, Apple M4, 10 cores, 16 GB)
| Initiative / Phase | Status | Tests at the end of the phase (unit / integration) |
|---|---|---|
| I1 P1 Domain model | done | 23 / – |
| I1 P2 Core read API | done | 53 / – |
| I1 P3 Storage and caching | done | 62 / 15 |
| I1 P4 Kafka write path | done | 64 / 21 |
| I1 P5 Budgets and redemption | done | 71 / 60 |
| I1 P6 Experimentation | done | 129 / 75 (+ 18 Python) |
| I1 P7 Rollout machinery | done | 166 / 88 (+ 18 Python) |
| I1 P8 Load testing | not started | – |
| Initiatives 2, 3a, 4 (3b, 3c are stretch, ask first) | not started | – |
The P1-P4 counts come from re-running `mvn -B verify` at each phase's final commit in a clean git worktree (2026-11-23).

**The 12 things to understand**
1. Reads vastly outnumber writes, so the answer is **precomputed** (the entitlement) and cached. The order service is never called on the read path.
2. "First order" has an explicit definition: refunds count, cancellations don't, guest orders count only once linked.
3. Order events carry a **snapshot plus a version**, not "something changed". Applying only newer versions makes duplicates and reordering harmless.
4. Money is `BigDecimal` (cents in Redis). Never `double`.
5. A cache brings its own failures: **stampede, synchronized expiry, misses for unknown users, cache outage**. Each one has a specific defence here.
6. Kafka delivers **at least once**. Exactly-once *effects* come from a dedupe table plus a version guard in one DB transaction, with the offset committed after the DB commit.
7. **Check and decrement must be one atomic operation.** The naive read-then-write gave away 4× the budget in our test.
8. An **idempotency key** plus a UNIQUE constraint is what makes retries safe. Claim the key *before* touching the budget.
9. The Redis budget is faster but has failure windows SQL does not have. SQL is the default for that reason.
10. Experiments: **hash the user into a bucket** (no stored assignment), log the exposure **at assignment**, and run the
    **SRM check before any conversion test**. A broken split means the arms are no longer comparable.
11. A new path ships in three steps, each a row update: **shadow** (serve the old answer and count disagreements,
    separating the expected definition change from the unexpected), a **sticky hash canary** (1 → 100%), and a **kill
    switch** that takes about 5 s, not a hard bound. A slow dependency needs timeouts **and a bulkhead**: a timeout alone
    let it stall users who never call it.
12. Every number in this file was measured on a laptop through Docker Desktop. It shows the mechanism, not production capacity.

---

## Initiative 1, Phase 1: Domain model and "first order" semantics

### What we built
The core domain types, with no database or API yet. Files: `discount-service/src/main/java/com/platform1/discount/entitlement/`:
- `FirstOrderPolicy`: which orders count.
- `OrderStateChange`: a validated order event.
- `Entitlement`: immutable, with `apply`.
- `RepeatTier`: NONE; BRONZE for 1-2 orders; SILVER for 3-9; GOLD for 10+ (synthetic thresholds). Also `OrderStatus`.
- The data design for all 7 plan tables (`entitlements`, `discount_rules`, `campaigns`, `redemptions`, `processed_events`,
  `experiments`, `exposure_log`), including the CHECK on `budget_remaining` and the UNIQUE `idempotency_key`. The tables were created in Phase 3.

### Why it exists
The product rule says "first-time buyers get a discount". Left vague, that phrase causes bugs months later: refund
farming, and guest/account mismatches. The plan requires the definition to be written down before any code.

### How it works
| Case | Counts as an order? | Why |
|---|---|---|
| Placed | yes | the discount is consumed at placement |
| Cancelled | no | the user never got the goods |
| Refunded | yes | otherwise buy → refund → rebuy farms the discount |
| Guest order, not linked to an account | no, until linked | no user ID to key on |

The order service sends an `OrderStateChange` with the user's current `countableOrderCount` and a per-user `version` that
always increases. `Entitlement.apply` ignores any event whose version is not newer (it returns empty). Otherwise it
sets `firstOrderEligible = (count == 0)` and the tier from the count. Cancelling your only order brings the count back to 0, so you are eligible again.
Version 0 means "never seen" (an unknown user is treated as new); real events start at 1. Gaps in versions are fine,
and a reused version is dropped as a duplicate. Risks: a wrong count from the producer stays until the next snapshot
(needs reconciliation), and a guest who links an account late looks new for a while (an abuse vector, Initiative 4).

### Decisions and alternatives we rejected
| Decision | Alternatives | Reason |
|---|---|---|
| Snapshot (count + version) events | "Order placed" delta events | Deltas give results that depend on arrival order, and redeliveries double-count |
| Per-user version as the ordering guard | Timestamps | Clocks differ between machines; ties are ambiguous |
| Stale or duplicate event = "ignore", not an error | Throw / dead-letter it | Duplicates are normal with Kafka; they must not pollute the dead-letter topic |
| Maven multi-module, Spring Boot 3.5.16, package-by-feature | Gradle; Boot 4.2.0; packages by layer | Maven was installed and is explicit; 3.5 has the widest library support; one package per feature maps to one phase |

### Wrong assumptions and what actually happened
| Assumed | What was true |
|---|---|
| Money columns would be `NUMERIC(12,2)` (the Phase 1 design doc) | The Phase 3 migration uses `numeric(14,2)`. The change was never recorded as a decision [UNVERIFIED reason] |

### Errors and problems faced
None in this phase. (Setup, 2026-11-22: `java -version` printed `openjdk version "17.0.17" 2025-10-21`, while JDK 21.0.8 was
also installed. Fix: `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`.)

### Failure experiments
None planned by the plan for this phase.

### Measurements
None (no performance work). Tests: 23 passing (`mvn -B verify`, re-run 2026-11-23 at commit `8fee0e0`).

### Where it differs from production
We made the product decisions ourselves; no stakeholders negotiated them. The order service that would produce the
count and version does not exist (it is simulated later). The tier thresholds are invented.

### Defend it
1. **How did you define "first order"?** First order on this platform, keyed by user ID. Refunded orders count and
   cancelled ones don't, so refund farming fails but a cancelled first order keeps the discount. Guest orders count
   only once linked to an account, because there is no user to attach them to before that.
2. **Why send a count and a version instead of "an order happened"?** A snapshot is idempotent: applying the same one
   twice changes nothing, and applying only newer versions makes the final state independent of arrival order.
3. **What happens if a cancel arrives before the placement it cancels?** The cancel has the higher version, so it is
   applied; when the older placement arrives, it is ignored as stale.
4. **Why is a stale event not an error?** Kafka redelivers by design. Treating normal redelivery as an error would
   flood the dead-letter topic and alerting with noise.
5. **Why immutable records?** `apply` returns a new value, so nothing is shared and mutated, and the domain needs no locks.

Easy to get wrong: (1) letting a refund reset eligibility; (2) using timestamps to order events; (3) treating a
duplicate event as a failure.

---

## Initiative 1, Phase 2: The core read API

### What we built
`POST /v1/discounts/evaluate`: give it a user and 1-50 items (product ID, list price), and it returns for each item the
list price, discount percent, final price, the rule that won and a reason. Key files:
- `api/DiscountController`, `api/EvaluationService`.
- `rules/RulesEngine` + `CampaignOverrideRule`, `FirstOrderRule`, `RepeatTierRule`.
- `rules/Pricing`.
- `web/ApiExceptionHandler`, `web/CorrelationIdFilter`, `application.yml`.

### Why it exists
Every product card needs a discounted price on the critical path of a page view. Product managers want to change
discount levels without a deploy, and money must be exact.

### How it works
1. Validation: 1-50 items, prices ≥ 0 with at most 2 decimals (and, since Phase 5, IDs limited to
   `[A-Za-z0-9._:-]{1,64}`). Bad input gets a 400 `application/problem+json` (RFC 7807) listing `{field, message}`.
2. One entitlement lookup per request (an unknown user counts as new), never one per item.
3. For each item, rule types are tried in a fixed order: **campaign override → first order → repeat tier → none**. The first type with
   an active, matching rule wins; priority breaks ties within a type. Winner takes all (no stacking), capped at `discount.max-percent` (50).
4. `Pricing`: discount amount = list × percent ÷ 100, rounded HALF_UP to cents; final = list − discount (so the two always add up).
5. Every request gets an `X-Correlation-Id` (a safe incoming one is kept, otherwise a UUID is generated), which goes into every log line.
   Metrics: `discount.evaluate` timer with a histogram, and `discount.items.evaluated{rule}`.

### Decisions and alternatives we rejected
| Decision | Alternatives | Reason |
|---|---|---|
| Strategy pattern, one class per rule type | A rules-engine library (Drools); if/else | Three rule types; the plan asks for the strategy pattern; a new type = a new class |
| Fixed precedence, winner takes all, a cap | Stacking discounts with a cap | Easy to explain and audit; the cap limits the damage from a bad rule |
| Round the discount amount, not the final price | Round the final price | list − discount = final always holds |
| One problem+json error shape; generic 500 | Spring defaults; exception text returned to the caller | Consistent for clients, no internals leaked |
| Sanitise the incoming correlation ID | Trust the header | A caller could inject newlines into our logs |
| JSON logs only in the `prod` profile; Clock injected | Always JSON; `Instant.now()` everywhere | Readable local logs; time-dependent code is testable |

### Wrong assumptions and what actually happened
| Assumed | What was true |
|---|---|
| 0.05 at 50% gives a final price of 0.03 (my test expectation) | The discount 0.025 rounds up to 0.03, so the final is **0.02**. The code was right, the test was wrong |
| `/actuator/prometheus` works in tests by default | Spring Boot turns metrics export off in tests; `@AutoConfigureObservability` turns it on |

### Errors and problems faced
| Error (verbatim) | Command | Root cause | Fix | Verified by |
|---|---|---|---|---|
| `cannot find symbol ... symbol: method contentType(org.springframework.http.MediaType) location: interface org.springframework.test.web.servlet.ResultActions` | `mvn -B verify` | A test helper named `post(String)` hid the static import `MockMvcRequestBuilders.post` | Renamed it `evaluate()`. The first sed rename missed lines (new error: `method andExpect ... location: class MockHttpServletRequestBuilder`); an anchored sed fixed it | 53/0 tests |
| `PricingTest.roundsDiscountAmountHalfUp ... but was: 0.02` | `mvn -B verify` | Wrong expectation (above) | Corrected the test | same run |
| `Status expected:<200> but was:<404>` | `mvn -B verify` | Metrics export off in tests | `@AutoConfigureObservability` | same run |
| `java.lang.UnsupportedClassVersionError: com/platform1/discount/DiscountServiceApplication has been compiled by a more recent version of the Java Runtime` | `java -jar discount-service/target/...jar` | `java` on PATH is 17 | Use `$JAVA_HOME/bin/java` | the app started; curl returned 200 |
| `no such file or directory: .../scratchpad/ds.log` | redirecting the app's log to a scratch file | the scratch directory did not exist | `mkdir -p` | the log was written |

### Failure experiments
None planned for this phase.

### Measurements
No latency numbers yet ([TBD], Phase 8). Functional check with curl on 2026-11-23: 19.99 at 20% → 15.99; the campaign SKU at
30% → 70.00; a price of −5 → 400 naming `items[0].listPrice`; the log showed "Commencing graceful shutdown" on stop.
The two prices were checked again on 2026-11-24 against the Compose stack.
Tests at the end of the phase: 53 (re-run at `f5b107f`).

### Where it differs from production
No real catalog traffic, no authentication (it is an internal service). Rules and entitlements were in-memory
placeholders until Phase 3 (`DefaultRuleCatalog`, `InMemoryEntitlementStore`), behind the ports `RuleCatalog` and `EntitlementReader`.

### Defend it
1. **Why the strategy pattern?** Each rule type is one class behind one interface, so adding a type does not touch the
   engine. The engine only knows the precedence order.
2. **Why BigDecimal, and where do you round?** `double` cannot represent 0.10 exactly, and the errors add up over 40
   items. We round only the discount amount, to cents, HALF_UP, and subtract it, so the numbers always reconcile.
3. **What does the 50% cap protect against?** A typo in a rule (90% instead of 9%) would otherwise give products away.
   The cap limits the damage and marks the reason "(capped)".
4. **Why validate list size and decimals at the edge?** An unbounded list is a denial-of-service vector, and sub-cent
   prices would force rounding on the way in. Rejecting early keeps the core simple.
5. **Why problem+json and a generic 500?** Clients get one machine-readable error shape. Internals (stack traces, SQL)
   never leak, and the correlation ID links the client's report to our logs.

Easy to get wrong: (1) rounding the final price instead of the discount; (2) one entitlement lookup per item (N+1);
(3) trusting client headers that end up in logs.

---

## Initiative 1, Phase 3: Storage and caching

### What we built
- **PostgreSQL** is the source of truth, with the schema managed by Flyway (V1: all 7 plan tables with constraints; V2: synthetic seed rules).
- **Redis** sits in front of PostgreSQL, using cache-aside.
- **The JVM** holds a small, background-refreshed cache of the rules.

Key files: `entitlement/EntitlementRepository`, `rules/JdbcRuleCatalog`, `cache/CachingEntitlementReader`,
`cache/EntitlementCache`, `cache/Ttl`, `cache/CachedRuleCatalog`, `db/migration/V1__initial_schema.sql`, `V2__seed_default_rules.sql`.

### Why it exists
Calling the order service on every page view overloaded a database built for checkout. Precomputing and caching fixes
that, but a cache creates its own failure modes, and each one needs a defence.

### How it works
1. Read: `CachingEntitlementReader` → a Caffeine loading cache (single-flight) → Redis key `ent:v1:{userId}` → on a miss,
   PostgreSQL → write back the value (TTL 10 min ± 20%), or an "absent" sentinel for unknown users (30 s ± 20%).
2. If Redis throws or times out (100 ms), we read PostgreSQL and skip the write-back. The cache is an optimisation, not a dependency.
3. After a write (Phase 4) the key is **deleted**, not overwritten.
4. Rules: `CachedRuleCatalog` keeps them in the JVM. After 30 s the next read still gets the old list immediately and triggers a
   background reload. A failed reload keeps the last good rules.
5. The upsert `INSERT ... ON CONFLICT (user_id) DO UPDATE ... WHERE entitlements.version < EXCLUDED.version` makes
   "apply only if newer" atomic inside PostgreSQL.

### Decisions and alternatives we rejected
| Decision | Alternatives | Reason |
|---|---|---|
| JdbcClient + plain SQL | JPA/Hibernate | The atomic `WHERE entitlements.version < EXCLUDED.version` / `WHERE budget_remaining >= :amount` statements are the point, and an ORM hides them. Every access is get/upsert by key, and Initiative 2 moves this data to ScyllaDB anyway |
| Flyway migrations, never auto-DDL | Hibernate `ddl-auto` | Schema changes are reviewed, versioned and repeatable (since Flyway 10 this needs `flyway-database-postgresql` too) |
| Key prefix `ent:v1:` | Plain `userId` | A value-format change can ship by bumping `v1`, without flushing Redis |
| Testcontainers (real PostgreSQL/Redis) | H2 in-memory | H2 behaves differently for JSONB, `ON CONFLICT ... WHERE` and locking: exactly what we test |
| Cache-aside with DB fallback | Write-through | Write-through makes Redis an availability dependency |
| Negative sentinel, 30 s | No negative cache | Without it, every unknown user hits the DB on every request |
| ±20% TTL jitter | Fixed TTL | Keys written together would expire together |
| Caffeine single-flight with zero retention | A second cache layer; a distributed lock | Coalesces loads without adding staleness; a lock adds failure modes |
| Delete on write | Overwrite on write | An older writer could overwrite a newer value |
| `refreshAfterWrite` for rules | `expireAfterWrite` | Expiry makes the unlucky request wait for the reload. Accepted cost: a rule change, pause or rollback takes up to ~30 s (plus one read) to show on each instance |
| Credentials only from env vars; a dev-only `local` profile | Defaults in `application.yml` | No secrets in code |

### Wrong assumptions and what actually happened
| Assumed | What was true |
|---|---|
| `mvn verify` runs the `*IT` classes | It reported only 53 tests: Surefire runs only `*Test`. Added the Failsafe plugin for `*IT` |
| A Caffeine refresh with an inline executor still returns the old value on the triggering read | It returned the new one (`but was: "v2"`). The test now queues refresh tasks to control the timing |

### Errors and problems faced
| Error (verbatim) | Command | Root cause | Fix | Verified by |
|---|---|---|---|---|
| `Failed to instantiate [com.platform1.discount.cache.CachedRuleCatalog]: No default constructor found` | `mvn -B verify` | Two constructors, neither marked for injection | `@Autowired` on the public one | the context starts |
| `CachedRuleCatalogTest.refreshReturnsTheOldValueFirstThenTheNewOne ... but was: "v2"` | `mvn -B verify` | The wrong assumption above | Queued executor in the test | test passes |
| `CachedRuleCatalogTest.refreshReturnsTheOldValueFirstThenTheNewOne:57 » ConcurrentModification` | `mvn -B verify` | Running queued tasks added new tasks during iteration | Drain a copy in a loop | 62/0 + 15/0 |

### Failure experiments
**Cache stampede.** In `EntitlementCacheIT#concurrentColdMissesForOneKeyLoadFromTheDatabaseOnce`, 32 threads miss one
cold key at the same moment, and the DB read is slowed by 300 ms.
- **Before:** single-flight bypassed on purpose (`return load(userId)`): "Wanted 1 time: But was **32** times".
- **After:** **1** database query. The code was restored. (2026-11-23, Apple M4 16 GB.)

**N+1 guard.** `EvaluateIoBudgetIT` asserts that a warm 40-item request does 0 rule queries and 0 entitlement DB reads.
The per-item "before" version was never built, so there is no before number.

Other evidence (tests that pass): a row inserted behind the cache stays invisible until the key is evicted (proves the
negative cache served it); `SchemaConstraintsIT` proves the duplicate `idempotency_key`, negative budget and
non-positive amount are rejected by the database itself.

### Measurements
Only the counts above. The TTL tests assert that values fall within 470-725 s and sentinels within 20-37 s, and that
50 keys written together get more than 10 distinct TTLs. All pass. Latency and hit rate: [TBD] (Phase 8).
Tests at the end of the phase: 62 unit + 15 integration (re-run at `6602a44`).

### Where it differs from production
A single Redis and a single PostgreSQL, with no replication lag, network partitions or real key skew. Single-flight is
per JVM: with N instances, a cold key can still cause N database reads. The cross-instance options (a lease in Redis,
`SET lock NX PX`, or probabilistic early refresh, "XFetch") were not built because they add failure modes of their own.
The last-good rule cache only helps a warm instance: a cold start with a bad rule row fails.

### Defend it
1. **What is a cache stampede, and how did you stop it?** A hot key expires and hundreds of requests miss it at once,
   all hitting the database. A loading cache lets only one request load the key while the others wait for its result:
   32 → 1 queries in our test.
2. **What if Redis is down?** Every Redis error falls back to PostgreSQL within a 100 ms timeout, and is counted
   (`entitlement.cache{result=error}`). The service gets slower, not broken.
3. **Why jitter the TTLs?** Keys written together (a warm-up, a deploy) would all expire in the same second and hit the
   database together. ±20% spreads that out.
4. **What does negative caching cost?** A new user's first order may take up to 30 s to become visible. The Kafka
   consumer deletes the key after a change, so in practice it is immediate.
5. **Why delete the key after a write instead of setting it?** Two writers can finish in the wrong order, and a SET
   from the older one would leave stale data cached. A DELETE makes the next read fetch the committed row.

Easy to get wrong: (1) letting Redis failures fail requests; (2) identical TTLs for keys written together; (3) thinking
in-process single-flight protects a whole cluster.

---

## Initiative 1, Phase 4: The write path through Kafka

### What we built
A consumer for `orders.placed` that updates entitlements safely. Failures go through `orders.placed.retry` (fixed
delay, non-blocking) to `orders.placed.dlt`, with the error recorded in the message headers. Key files:
- `consumer/OrderEventListener`, `consumer/EntitlementEventProcessor`, `consumer/OrderEventParser`.
- `entitlement/KnownUsers`, `db/migration/V3__known_users.sql`.
- Redis and Kafka added to `infra/docker-compose.yml`.

### Why it exists
Kafka delivers **at least once**: crashes and rebalances redeliver. Events can also arrive "late" (an older version after a
newer one) or before the user exists. A naive consumer double-applies, moves state backwards, or drops events.

### How it works
1. The message key is the user ID, so one user's events stay in order on one partition (3 partitions).
2. Parse in the listener. Bad JSON or invalid fields → `InvalidEventException` → straight to the DLT (a "poison pill" must never block the partition).
3. One database transaction:
   1. Is the user in `known_users`? If not, throw (retryable) → retry topic.
   2. `INSERT INTO processed_events ... ON CONFLICT DO NOTHING`. 0 rows = duplicate, skip.
   3. Apply the event only if its version is newer, in Java and again in SQL (so two consumers racing during a rebalance cannot move state backwards).
   4. Commit, then delete the Redis key.
4. The listener returns, and only then does Spring commit the Kafka offset (`ack-mode=record`, auto-commit off).

### Decisions and alternatives we rejected
| Decision | Alternatives | Reason |
|---|---|---|
| Commit the offset after the DB commit | Commit first | Committing first loses events on a crash; the cost of this way is duplicates, which we handle |
| Dedupe row + update in the same transaction | Kafka exactly-once transactions | Kafka EOS covers Kafka-to-Kafka, not an external PostgreSQL |
| `@RetryableTopic` with one `.retry` topic and a `.dlt` | Retry inside the listener (sleep) | Blocking stalls every user on that partition and risks rebalances |
| Evict the cache *after* commit | Before commit | A reader between the eviction and the commit would re-cache the old row |
| `known_users` table (**a deviation**: not in the plan's table list) | Apply anyway; block until the user appears | Without it the plan's "event before user exists" case cannot happen; blocking stalls the partition |
| `apache/kafka:3.8.1` | 3.9.0 | 3.9.0 would not start under Testcontainers (error below) |

### Wrong assumptions and what actually happened
| Assumed | What was true |
|---|---|
| `@RetryableTopic` has `attemptsExpression` | It doesn't; `attempts` is a String that accepts `${...}` |
| `@ServiceConnection` sets `spring.kafka.bootstrap-servers` | It doesn't; the raw test consumer polled `localhost:9092`, so read `KafkaConnectionDetails` instead |
| The DLT error header is `kafka_dlt-exception-message` | In this Spring Kafka version it is `kafka_exception-message` |
| Kafka 3.9.0 works with Testcontainers 1.21.4 | It doesn't (below); 3.8.1 does |

### Errors and problems faced
| Error (verbatim) | Command | Root cause | Fix | Verified by |
|---|---|---|---|---|
| `cannot find symbol symbol: method attemptsExpression() location: @interface org.springframework.kafka.annotation.RetryableTopic` | `mvn -B -q verify -DskipTests` | Wrong attribute name | `attempts = "${events.orders-placed.max-attempts}"` | compiles |
| `ContainerLaunchException: Timed out waiting for log output matching '.*Transitioning from RECOVERY to RUNNING.*'`; container log: `java.lang.IllegalArgumentException: requirement failed: advertised.listeners cannot use the nonroutable meta-address 0.0.0.0. Use a routable IP address.` | `mvn -B verify` | Testcontainers 1.21.4 `KafkaContainer` vs Kafka 3.9.0. A standalone `docker run` worked, and a probe showed the generated start script and entrypoint were correct; the exact mechanism is [UNVERIFIED] | Pin `apache/kafka:3.8.1` | the probe printed `STARTED`; 21/0 integration tests |
| DLT tests `<<< FAILURE!` after 40 s (exact message not captured) | `mvn -B verify` | The test consumer used the unset bootstrap property | `KafkaConnectionDetails` | the DLT tests pass |
| `AssertionError: header kafka_dlt-exception-message missing; present: [kafka_exception-fqcn, kafka_exception-cause-fqcn, kafka_exception-message, ...]` | `mvn -B verify -Dit.test=OrderEventFlowIT` | Wrong header name | `KafkaHeaders.EXCEPTION_MESSAGE` | 64/0 + 21/0 |
Dead end: piping `mvn verify` into `grep | head -30` cut off the output, and the first diagnosis read stale reports. Always log to a file, then search it.

### Failure experiments
Written as tests against real Kafka, PostgreSQL and Redis (`OrderEventFlowIT`, 6 cases, all pass):
- A known user's event is applied, and the cached "absent" sentinel is evicted after commit, so the next read sees the new state.
- The same event ID sent twice → one `processed_events` row, and the `duplicate` counter goes up.
- Version 2 then version 1 → the final state is version 2, and the `stale` counter goes up.
- An event for an unregistered user → not applied; once the user is registered it is applied via the retry topic.
- A user who never appears → DLT after the configured attempts (3 in the test, 4 by default), with header "Listener failed; user not yet known: ...", and no `processed_events` row.
- Malformed JSON → straight to the DLT with "invalid orders.placed payload".
A killed-consumer drill is part of Initiative 4.

### Measurements
None (consumer lag and throughput: [TBD]). Tests at the end of the phase: 64 unit + 21 integration (re-run at `d709b61`, 48 s).
Local check 2026-11-24: one event sent with `kafka-console-producer.sh` changed user u1 from first-order (20%) to BRONZE (5%).

### Where it differs from production
A single broker with replication factor 1, no schema registry (JSON instead of Avro/Protobuf), no real user-service
stream (tests register users), synthetic events. Failure modes not handled yet: a long database outage sends every
event to the DLT once the attempts run out (4 by default); a failed eviction after commit leaves Redis stale until the TTL expires (counted as `entitlement.cache{result=error}`).

### Defend it
1. **What happens if an event is processed twice?** The second insert into `processed_events` hits the primary key and
   does nothing, so we skip it. Even without that, the version guard would refuse to apply the same version again.
2. **Why commit the offset after the DB commit, and what does it cost?** If we crash between the two, the event is
   redelivered instead of lost. The cost is that duplicates are possible, which is why processing is idempotent.
3. **What if an event arrives before the user exists?** It goes to a retry topic with a delay, so other users' events
   keep flowing. If the user never appears, it lands in the DLT with the reason in the headers.
4. **What is a poison pill?** A message that can never be processed (for example, bad JSON). If it fails inside the
   deserializer it blocks the partition forever. We parse in the listener and send it straight to the DLT.
5. **Why not Kafka exactly-once?** Kafka transactions make Kafka-to-Kafka pipelines exactly-once. Our side effect is a
   PostgreSQL write, which Kafka cannot include, so we make the effect idempotent instead.

Easy to get wrong: (1) committing offsets before the database work; (2) dedupe row and state change in separate
transactions; (3) retrying by sleeping inside the listener.

---

## Initiative 1, Phase 5: Budgets and redemption

### What we built
Campaign budgets and per-user caps, enforced atomically in two interchangeable ways, plus idempotent redemptions:
- **Option A** `SqlBudgetLedger`: conditional SQL, plus a counter table `user_campaign_spend` (V4, **a deviation**: not in the plan's tables).
- **Option B** `RedisBudgetLedger`: Lua scripts `reserve.lua`, `load.lua` and `release.lua` (in `src/main/resources/budget/`).
- `RedemptionService` and `POST /v1/redemptions` with an `Idempotency-Key` header: 201 created, 200 replay
  (`Idempotent-Replayed: true`), 409 key reused with a different body, 422 rejected with a `reason`, 404 unknown campaign.
- `budget.ledger: sql|redis` (default `sql`). An unknown name fails at startup.
- Metrics: `redemptions{ledger,outcome}`, `redemption.latency{ledger}`, `budget.release.failures`.
- Test-only: a deliberately broken `NaiveReadThenWriteLedger`, the shared `BudgetLedgerContract`, and the experiments
  `BudgetRaceExperiment` and `BudgetThroughputExperiment`. Raw data is in `docs/data/`.

### Why it exists
On a sale day thousands of checkouts hit one campaign at once. A "check, then subtract" lets many requests see the
same remaining budget, so the campaign overspends. Mobile clients time out and retry, so the same spend arrives
twice. Both lose money silently.

### How it works
**Option A**, in one transaction:
1. If amount > cap → USER_CAP_EXCEEDED. This covers a user's first spend; the `WHERE` below only guards the update path.
2. `INSERT INTO user_campaign_spend ... ON CONFLICT (user_id, campaign_id) DO UPDATE SET spent = user_campaign_spend.spent + EXCLUDED.spent WHERE user_campaign_spend.spent + EXCLUDED.spent <= :cap`. 0 rows → cap exceeded.
3. `UPDATE campaigns SET budget_remaining = budget_remaining - :amount WHERE campaign_id = :campaignId AND status = 'ACTIVE' AND budget_remaining >= :amount`. 0 rows → rejected.

PostgreSQL evaluates each condition under the row lock against the latest committed value. Locks are always taken in
the same order (key, then user row, then campaign row), so deadlock cycles cannot form.

**Option B**: `reserve.lua` checks the cap and the budget and decrements both, as one atomic script.
- Keys: hash `budget:{c}` (`remaining`, `cap`, `epoch`), `budget:{c}:u:<user>`, and `budget:{c}:gen`.
- Money is stored as integer cents. The `{c}` hash tag puts all of a campaign's keys in one Redis Cluster slot.
- While a campaign is loaded, Redis is authoritative. It is rebuilt from `budget_total − SUM(redemptions)` plus per-user SUMs.
  In this mode, `campaigns.budget_remaining` is not maintained.
- `invalidate()` must be called on every pause or edit, because the script never reads PostgreSQL. It does INCR `gen`
  (which is never deleted), then SCAN + one DEL.
- `load.lua` refuses with -5 if `gen` moved after the loader read PostgreSQL. `release.lua` only credits a reservation
  whose `epoch` matches.

**Redemption flow:**
1. If the key exists → replay it, or 409 if the body differs.
2. `prepare()`: Redis loads the campaign here, outside the transaction.
3. One transaction: **INSERT the redemption row first** (this claims the key), reserve budget, commit.
   A concurrent twin with the same key waits on the unique index. If the first transaction commits, the twin replays
   it; if it rolls back (rejected), the twin is evaluated on its own.
4. If anything fails after the reserve: SQL rolls back the spend; Redis calls `release` with the epoch.

### Decisions and alternatives we rejected
| Decision | Alternatives | Reason |
|---|---|---|
| Check and decrement in one atomic operation | Read in Java, then write | The naive way overspent 300% (below) |
| Per-user cap as a counter row + conditional upsert | `SUM(redemptions)`; `FOR UPDATE` on the campaign; advisory lock | SUM is racy and O(n); locking the campaign serializes everyone |
| Rejection = exception inside the transaction | (none recorded) | A partial update (cap incremented, budget short) rolls back automatically |
| Rejections are not stored under the key | Store and replay rejections | A retry after a 422 is evaluated again (it can never double-spend) |
| Claim the key before reserving | Reserve first (the first version) | Reserve-first let a twin be rejected by its own winner's spend (below) |
| Redis load before the transaction (`prepare`) | Load inside it; a second transaction (REQUIRES_NEW) | Inside, it double-counts our own uncommitted row; REQUIRES_NEW needs a second pooled connection per request (pool of 10) |
| Redis authoritative while loaded; PostgreSQL redemptions are the durable record | Redis as the only record | Redis persistence is not durable enough for money |
| Integer cents; Lua script | Decimals in Lua; `WATCH/MULTI`; `DECRBY` then roll back | Lua numbers are doubles; WATCH retries pile up under contention; DECRBY briefly shows a negative budget and cannot check the cap |
| No `Location` header on 201 | Point to `/v1/redemptions/{id}` | That GET does not exist (not in scope) |
| Default ledger `sql` | `redis` | Option B has an unfixed overspend window (below) |

### Wrong assumptions and what actually happened
| Assumed | What was true |
|---|---|
| Class-level `@Validated` is needed to validate the header | It turned a bad `Idempotency-Key` into a 500. Spring MVC 6.1 validates headers itself and returns 400 |
| Concurrent same-key requests all reach the unique insert | With a tight cap or budget, the twin was rejected first and returned 422 (found by the review) |
| Option B "never overspends" after a reload (written in my first docs) | **False.** A reload counts only committed redemptions. Reservations in flight at that instant are forgotten, and if they commit, the campaign overspends by that amount |
| Loading Redis state inside the redemption transaction is fine | It counted our own uncommitted row: remaining 5.00 instead of 7.50 |
| `KEYS` is fine for `invalidate` (first draft) | `KEYS` blocks Redis over the whole keyspace; replaced with `SCAN` before any test ran |

### Errors and problems faced
| Error (verbatim) | Command | Root cause | Fix | Verified by |
|---|---|---|---|---|
| `RedemptionControllerTest.missingOrMalformedKeyAndBadAmountsAre400:82 Status expected:<400> but was:<500>`; log: `jakarta.validation.ConstraintViolationException: redeem.key: must match "[A-Za-z0-9._:-]{8,128}"` | `mvn -B verify -Dtest=RedemptionControllerTest -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=RedemptionServiceIT` | `@Validated` → AOP validation → unmapped exception | Removed `@Validated`; also mapped `ConstraintViolationException` → 400 | 5/0 + 12/0 |
| `...concurrentSameKeyRetriesReplayEvenWhenCapOrBudgetIsExactlyOneSpend(String, String)[1] ... Expecting empty but was: [Rejected[reason=USER_CAP_EXCEEDED], ...` (all 4 cases) | `mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='RedemptionServiceIT,RedisBudgetLedgerIT'` | Reserve ran before the key was claimed | Insert first | 0 rejected afterwards |
| `RedisBudgetLedgerIT.releaseOfAPreReloadReservationDoesNotInventBudget expected: 9.00 but was: 13.00` | same | `release` credited budget the reload never subtracted | Epoch fencing | 9.00 afterwards |
| `RedemptionServiceIT.retryWithTheSameKeyReturnsTheOriginalAndSpendsOnce(String)[2] expected: 7.50 but was: 5.00` (and every other Redis case) | `mvn -B verify` after the insert-first change | **My fix introduced it**: the load ran inside the transaction and counted our own row | `prepare()` before the transaction | 71/0 + 60/0 |

The adversarial review (5 reviewers, each finding checked by 2 skeptics) found 18 issues: 14 confirmed, 4 refuted.
- **Confirmed and fixed with tests:** the same-key twins; `release` inventing budget; a stale loader able to undo a pause; body validation errors losing the field list; a `Location` pointing at a 404; U+0000 in IDs causing a 500; the rejection test never actually retrying.
- **Confirmed and documented, not fixed:** the reload-in-flight overspend; stale AOF/RDB restores; the docs mixing pool saturation with row-lock serialization (now stated as a confound).

### Failure experiments
| What we did on purpose | Before | After |
|---|---|---|
| Naive read-then-write vs atomic (`BudgetRaceExperiment`): budget 100.00, 400 × 1.00, 32 threads, 5 runs, no artificial delay | naive: **400** accepted in every run, overspend **300.00**; remaining wrongly left at 55-79 (23:29), 70-89 (23:34), 69-81 (23:58 IST) because of lost updates | SQL: **100** accepted, 0.00 overspend, 0.00 remaining in all 3 executions; Redis: the same in the 2 executions that included it (23:34, 23:58) |
| Removed the "load once" guard from `load.lua`; 200 cold requests on a 50.00 budget | **112, 83, 77** accepted (3 runs) | 50 |
| 16 concurrent same-key requests, cap or budget = one spend | **9 / 10 / 15 / 15** wrongly Rejected (sql-cap / sql-budget / redis-cap / redis-budget) | 0 (1 Created + 15 Replayed) |
| Redis `release` after invalidate + reload, on a 10.00 campaign | remaining **13.00** (money invented) | 9.00 |
- The `CHECK (budget_remaining >= 0)` constraint never fired for the naive ledger, because every value it wrote was ≥ 0.
- Race timings, which are not a benchmark: naive 51-133 ms per run, SQL 137-254 ms, Redis 338-359 ms cold, then 27-82 ms.
- Correctness tests, which pass for both ledgers:
  - 100 attempts on 10.00 → exactly 10 accepted.
  - 40 same-user attempts on a 3.00 cap → exactly 3 accepted.
  - 20 concurrent same-key requests → 1 Created + 19 Replayed, with one spend.
  - 100 distinct keys on 10.00 → exactly 10 rows summing to 10.00.
- The "drop the UNIQUE constraint → duplicate spend" experiment is left for Initiative 4, scenario c, where the plan puts it.

### Measurements
`mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetThroughputExperiment`, Apple M4 (10 cores,
16 GB), Docker Desktop 8 GB, PostgreSQL 16 + Redis 7 via Testcontainers, connection pool of 10. One hot synthetic campaign,
3000 × 1.00 per run, 1 warm-up + 5 measured runs (range shown).
- **Before** = code before the review fixes, 2026-11-23 23:41 IST ([data](data/phase-5-budget-throughput-before-review-2026-11-23.csv)).
- **Final** = after the fixes, 23:58 IST ([data](data/phase-5-budget-throughput-final-2026-11-23.csv); p50 and p95 are in the CSV).
| Mode, ledger, threads | ops/s before → final | p99 ms before → final |
|---|---|---|
| ledger only, SQL, 8 | 1719-2073 → 1929-2255 | 11.2-14.5 → 10.8-12.5 |
| ledger only, SQL, 32 | 1760-1820 → 1842-2022 | 107-154 → 142-159 |
| ledger only, Redis, 8 | 10370-11521 → 11078-13206 | 1.1-2.2 → 0.98-1.57 |
| ledger only, Redis, 32 | 14644-17208 → 15233-18596 | 5.7-13.6 → 4.3-13.2 |
| end to end, SQL, 8 | 668-1184 → **1792-1898** | 24.9-49.8 → 8.95-11.3 |
| end to end, SQL, 32 | 630-1143 → **1571-1755** | 176-366 → 118-141 |
| end to end, Redis, 8 | 3295-3455 → 2702-3171 (slower) | 3.9-5.0 → 3.7-9.1 |
| end to end, Redis, 32 | 2660-3747 → 3043-3561 | 80-146 → 37-46 |
0 errors, and money conserved in every run (accepted × 1.00 = budget_total − remaining = SUM(redemptions)).
- **SQL doesn't scale with threads.** It gains nothing from 8 → 32, while p99 grows about 10× (before) and 12× (final).
  That fits the single hot row lock, but the pool of 10 is a confound we did not separate: [TBD].
- **End-to-end SQL changed after the fix.** Before, it fell run over run (1184 → 668); after the insert-first change it is higher and stable.
  - Why it improved is a hypothesis only, [UNVERIFIED]: the hot row lock is now taken last.
  - Why it used to degrade was never found. Candidates: growing indexes, autovacuum, Docker VM I/O.
- **End-to-end Redis at 8 threads got slower** after the fix: an extra `EXISTS` per request, and a longer transaction.

### Where it differs from production
A laptop and synthetic campaigns. A single PostgreSQL and Redis (no replicas, cluster or failover), Docker VM
networking, a pool of 10. No reconciliation job, and no campaign admin API, so only tests call `invalidate()`.

Option B failure modes:
- **Reload during in-flight reservations:** it can overspend by the in-flight amount. This is real and not fixed;
  closing it needs a committed "pending" row written before the Redis spend.
- **Crash between the Redis spend and the commit:** budget leaks (spent, never recorded) until the next reload. Safe direction.
- **Invalidate between `prepare` and `reserve`:** the in-transaction reload counts our own row once more. The result is
  an under-spend and a stricter cap (safe direction), and it is not fixed.
- **Ambiguous commit:** the commit succeeded but the client saw an error, so we released anyway. Redis then shows more
  budget than was really spent, until reconciliation.
- **Stale AOF/RDB restore:** spent budget comes back, so every campaign must be invalidated after any Redis restart.
- **Eviction:** budget keys need `noeviction`.
- **Large campaigns:** `load.lua` loads every user key in one call.

### Defend it
1. **How do two concurrent requests avoid spending the last unit?** The check and the decrement are one statement:
   `UPDATE ... SET budget_remaining = budget_remaining − :amount WHERE budget_remaining >= :amount`. PostgreSQL evaluates
   it under the row lock against the latest value, so the second request updates 0 rows and is rejected. In Redis, one Lua script does the same.
2. **Why didn't the CHECK constraint catch the naive overspend?** The naive code reads 1.00, and many threads all write
   0.00: many spends, one decrement (a lost update). Every value written is ≥ 0, so the constraint never fires. It accepted 400 spends on a budget of 100.
3. **What does an idempotency key protect against that retries can't?** Retries are what *create* duplicates. The key
   lets the server recognise a repeat and return the original result. The UNIQUE index decides concurrent twins, and
   claiming the key first makes the twin wait and replay.
4. **SQL or Redis: which would you ship?** The Redis ledger alone was 5-9× faster, but end to end only about 1.5-2× (and
   slower than before at 8 threads), because both write the durable row to PostgreSQL. SQL has no crash window and pauses
   work instantly, so it is the default. Redis is only for proven hot campaigns, and only after the reload window is closed.
5. **What did the review catch that you missed?** Same-key twins wrongly rejected when the cap was tight, Redis
   compensation inventing money, and a false "never overspends" claim in my own docs. Lesson: test at the edges (cap = amount),
   and treat "can never happen" as a claim to verify.

Easy to get wrong: (1) reserving before claiming the idempotency key; (2) loading cache state inside a transaction
that has already written (it reads your own uncommitted row); (3) compensating without a fencing token after a reload.

---

## Initiative 1, Phase 6: Experimentation

### What we built
A/B testing for discount levels, built into the evaluate path, plus the tools to analyse a test. Key files:
- `experiment/Bucketing`: `murmur3_x86_32(utf8(userId + "|" + experimentId), seed 0)`, read as unsigned, mod 100.
- `experiment/Experiment`, `Variant`: the definition, its validation, and a **ramp-stable** split of the 100 buckets.
  A variant can override rule params (for example the first-order percent).
- `experiment/ExperimentCatalog`: the running experiment, cached in the JVM and validated against the current rules.
- `experiment/ExposureLogger`, `ExposureRepository`: one exposure per user per experiment, deduplicated, written in
  the background.
- `experiment/ExperimentService` + `api/EvaluationService`: assign the user, record the exposure, apply the variant,
  and return `"experiment": {"experimentId", "variant"}` in the evaluate response.
- `db/migration/V5__experiment_constraints.sql`: at most one RUNNING experiment, and an index for the analysis export.
- `rules/*Rule.validate` / `paramNames`: an override is checked when the experiment loads, not when a user hits the rule.
- `analysis/ab_analysis.py` (Python 3.9, standard library only): the SRM check, then a two-proportion z-test.
- Test-only: `ConversionSimulationExperiment` (the simulator) and `BucketingExperiment`. Raw data is in `docs/data/phase-6-*`.
- Metrics: `experiment.requests` and `experiment.users` per variant; `experiment.exposures{result}` and
  `experiment.exposures.queued`; `experiments.invalid`, `experiments.load.failures`, `experiments.unavailable` and
  `experiments.definition.age`.

### Why it exists
Product wants to know whether a bigger first-order discount (25% instead of 20%) brings in enough extra buyers to pay
for itself. A controlled experiment answers that, and it needs three things done right:
1. **Assignment.** The same user always sees the same variant, on every instance, without a lookup.
2. **Exposure.** We know exactly who saw which variant, once per user.
3. **Analysis.** We can tell a real difference from noise, and we notice when the data itself is broken.

### How it works
**Bucketing.** `bucket = unsigned(murmur3(userId + "|" + experimentId)) mod 100`. Murmur3 scatters similar inputs
(its "avalanche" property), so a user's bucket in one experiment says nothing about their bucket in another.
- The experiment ID is part of the key, so each experiment shuffles users independently.
- `|` is not allowed in IDs, so the key is unambiguous ("ab"+"c" and "a"+"bc" differ).
- The hash is read as **unsigned**. `Math.abs(Integer.MIN_VALUE)` is negative, and a signed `floorMod` disagrees with
  other languages (bucket 81 instead of 77 for `user-42|first-order-pct`).
- Seed 0 is passed explicitly, because commons-codec's one-argument `hash32x86(byte[])` uses seed 104729.
- There is no stored assignment: any service, or the analysis, can recompute a user's variant.

**Allocation that survives a ramp.** Variant *i* owns buckets `[start_i, start_i + floor(weight_i × traffic / 100))`,
where `start_i` is the sum of the earlier weights. For a 50/50 test:

| traffic | control | treatment | not in the test |
|---|---|---|---|
| 10% | 0-4 | 50-54 | 5-49, 55-99 |
| 100% | 0-49 | 50-99 | none |

- **Ramping never moves anyone.** Raising traffic only adds buckets to each range, so nobody already in the test switches variant.
- **The effective split can differ from the weights.** The floor rounds down, so 34/33/33 at 50% gives 17/16/16
  buckets. `bucketsPerVariant()` returns that effective split, and the SRM check must use it.
- **Weights must not change while a test runs.** Changing them moves range boundaries, so a new split means a new experiment ID.

**Catalog.**
- **Where the experiment comes from.** The served experiment is the `experiments` row with `status = 'RUNNING'`.
  There can be at most one, enforced by a partial unique index.
- **Caching.** The definition is cached in the JVM with `refreshAfterWrite` (30 s), like the rule cache, so there is
  no database call on the hot path.
- **Failed refresh.** A failed refresh keeps the old definition, and `experiments.definition.age` shows how stale it is.
- **Fail closed on bad config.** A definition is NOT served if it:
  - does not parse;
  - has an unknown JSON field (`overides`);
  - names a rule that does not exist;
  - uses an override key the rule does not read (`pct`, `GLOD`);
  - makes the merged params invalid (`"35%"`).

  It is logged and counted as `experiments.invalid`, and users get normal prices.
- **Fail open on an outage.** If the first load fails, the request is served without an experiment
  (`experiments.unavailable`) instead of failing.

**Evaluate.**
1. Load the entitlement (as before).
2. `assign(user)`: a pure calculation from the cached definition.
3. **Record the exposure now, before any rule runs.** This is "intent to treat": a failure later in the request
   cannot remove the user from one arm (see F2).
4. Apply the variant's overrides to the **current** rules. Override keys win; the rule's other params are kept.
5. Evaluate as before, and return the experiment and the variant.

**Exposure log** (`ExposureLogger`).
1. **Repeat views.** An in-JVM set of (experiment, user) pairs (Caffeine, 100,000 entries, 1 h) skips repeat views
   with no I/O (`result=duplicate`).
2. **New pairs.** A new pair goes into a bounded queue (10,000 entries). If the queue is full, the exposure is dropped and
   counted (`dropped`); the request is never blocked.
3. **Writes.** A background writer runs every 200 ms and inserts batches of 500 with
   `ON CONFLICT (user_id, experiment_id) DO NOTHING`. The primary key is the real deduplication across instances and
   restarts, and the first write wins (`logged` / `already_logged`).
4. **Failed writes.** If a batch fails (database down, or the 5 s statement timeout), the original exposures, with
   their original timestamps, go back on the queue (`retried`). They are given up after 5 attempts (`failed`). A
   connection failure ends the run instead of trying every batch. A data error (such as a foreign key) is retried row
   by row, so one bad row cannot sink a batch, and that row is given up at once.
5. **Shutdown.** The writer's lifecycle phase stops after the web server has drained its requests, and before the
   DataSource closes. It then flushes for at most `shutdown-timeout` (5 s).

**Analysis** (`ab_analysis.py`). It joins exposures with orders. A user converts if they have an order at or after
their first exposure; an earlier order cannot have been caused by the variant.
1. **SRM check first.** A chi-square goodness-of-fit test compares the observed users per variant with the effective
   split. If p < 0.001, the report says NOT TRUSTWORTHY and the script exits 2: the arms are no longer comparable,
   whatever the conversion numbers say.
2. **Two-proportion z-test** for each variant against control. z and p use the pooled standard error, which assumes
   no difference; the 95% confidence interval of the difference uses the unpooled one.

Exit codes: 0 = analysed; 2 = SRM; 1 = bad input (a variant missing from `--expected`, an unreadable file or timestamp).

**Simulator** (`ConversionSimulationExperiment`, SYNTHETIC).
- **Setup.** The real service runs on a random port, with real PostgreSQL and Redis.
- **Users.** Each new user views one page of 40 products over HTTP. 10% are deal-seekers, whose page also contains `promo-sku-1` (30% campaign).
- **Conversion.** A user converts with probability `0.04 + 0.003 × d` (plus 0.03 for deal-seekers), where `d` is
  the highest discount the API actually returned (0 on an error). It never reads the variant name, so a variant only moves
  conversion if the service really changed prices. Expected rates: control 10.6%, treatment 11.95%.
- **Reproducibility.** There is one random-number generator per user, seeded from (seed, user index), so reruns are identical.

### Decisions and alternatives we rejected
| Decision | Alternatives | Reason |
|---|---|---|
| Murmur3 from commons-codec (**new dependency**; version from the Spring Boot BOM, no transitive dependencies) | Hand-rolled Murmur3; Guava; `String.hashCode` | A tested library, pinned by test vectors from an independent implementation; Guava is large; `String.hashCode` correlates experiments (F1) |
| Key `userId + "\|" + experimentId`, unsigned, seed 0 | Plain concatenation; `Math.abs` / `floorMod` | An unambiguous key; the same bucket in every language |
| Ramp-stable ranges | Split the enrolled buckets by weight; a second hash for traffic | The naive split moved ~50% of enrolled users per ramp step, ours 0 (F1); one hash keeps the plan's formula |
| 100 buckets | 10,000 | The plan's formula; 1% steps are enough here; the floor's effect is documented and handled by the SRM split |
| At most one RUNNING experiment, enforced by a partial unique index (**a deviation**: V5 is not in the plan, and the plan does not restrict this) | Several experiments, or "layers" of mutually exclusive traffic | No interaction between experiments; the response has a single `experiment` field; layers are listed as the production version |
| A variant = param overrides merged into the CURRENT rules per request | Separate rule rows per variant; a frozen copy of the rules | Rules stay data, and a rule change reaches every arm at the same moment |
| Fail closed on an invalid experiment | Serve it and let bad params fail | A typo gave 999 errors in one arm (F2) |
| Check only the override's keys, but the merged values | Check every key of the merged rule (the first version) | The first version let a harmless base-rule edit stop a running experiment (review C5) |
| Exposure at assignment (intent to treat) | After a successful response | Variant-specific errors then silently remove users: SRM p=7.46e-14 (F2) |
| Asynchronous batched writes + in-JVM dedupe + the primary key | A synchronous INSERT per request; a Kafka topic; Redis `SET NX` | No database write on the hot path; the key is the guarantee; Kafka for exposures is not in the plan |
| Retry the original exposure from the queue | Forget it and wait for the user's next request (the first version) | That version lost users who never returned and moved the timestamp later, which biases the result (review C2) |
| Statement timeout, pgjdbc `socketTimeout`, a bounded final flush | Rely on Hikari's `connection-timeout` | That only bounds borrowing a connection; a stuck write held the writer and could hang shutdown (review C1) |
| Conversion = an order at or after the first exposure | Any order | An earlier order cannot be caused by the variant |
| Analysis in Python, standard library only | Java; scipy | The language analysts use; scipy is not installed here; independent of the service's code; verified against closed forms and by calibration |
| SRM alarm at p < 0.001 | 0.05 | The check runs on every experiment and a false alarm stops it; at 0.001 we saw 1 false alarm in 2,000 runs |
| Simulated conversion driven by the discount actually returned | A fixed rate per variant label | It proves the service changed prices; each variant still has its own underlying rate, as the plan asks |
| Simulator as a test-tree `*Experiment` with Testcontainers | A standalone tool against Compose | The same convention as Phase 5; reproducible with one command |

### Wrong assumptions and what actually happened
| Assumed | What was true |
|---|---|
| `String.hashCode` on sequential IDs would be lumpy and follow signup order | It is **too** even (chi2 3.232 on df 99), and drifts less than Murmur3. The real flaw: 97.99% of users land in the same arm of two experiments |
| Lost exposures do not bias the result (my first Javadoc) | **False.** Recovery depended on the user returning, and returning can depend on the variant (review C2) |
| Hikari's `connection-timeout` protects the writer | It only bounds borrowing; a stuck statement had no timeout (review C1) |
| Checking every key of the merged rule is harmless | A base-rule key that pricing ignores made every experiment on that rule invalid (review C5) |
| Using the nominal 34/33/33 instead of the effective 17/16/16 would trip SRM at 49,000 users | p = 0.0052, short of the 0.001 alarm; the wrong expectation only shows at larger samples (490,000) |
| 2 users vs 0 is an SRM | chi2 = 2, p = 0.16: not detectable; the test now uses 30 users |
| Re-stubbing with `when(mock.call(anyList()))` does not call the mock | It calls the earlier answer once, with an empty list |

### Errors and problems faced
| Error (verbatim) | Command | Root cause | Fix | Verified by |
|---|---|---|---|---|
| Log line `Experiment exp-1 is invalid and will not be served: null` | `mvn -B verify -pl discount-service -Dtest=...ExperimentCatalogTest... -Dit.test=ExperimentCatalogIT` | `Map.copyOf` threw an NPE for a null param value | Explicit check that names the field | the log then read `has a null 'percent'` |
| `AssertionError: 1 != 2` in `test_only_orders_at_or_after_the_first_exposure_count` | `python3 -m unittest discover -s discount-service/analysis -v` | My fixture gave u9 no order | Fixed the expectation | 15/15 |
| `AssertionError: 0.005212748006570094 not less than 0.001` | same | Wrong assumption (table above) | 490,000 users | 15/15 |
| `ExposureLoggerTest.aFailedWriteIsRetried...:106 » ArrayIndexOutOfBounds Index 0 out of bounds for length 0` | `mvn -B verify -pl discount-service -Dtest='ExposureLoggerTest,...' -Dit.test='ExposureLoggerIT,...'` | Re-stubbing called the old answer | `doThrow().doAnswer().when()` | 11/11 |
| `AssertionError: 0 != 2` in `test_an_empty_arm_is_reported_as_srm_not_a_crash` | the Python command above | 2 vs 0 is not an SRM | 30 users, and a check that 2 users no longer crash | 18/18 |
| `FileNotFoundError: [Errno 2] No such file or directory: '.../scratchpad/sim-aa-exposures.csv'` (traceback, exit 1) | regenerating the reports with a wrong path | `main` did not catch I/O errors | `ERROR: ...` and exit 1 | `missing-file exit=1` |

The adversarial review (workflow `wf_a8304377-6d6`: 3 reviewers, then 1 skeptic over every finding) found 18 issues;
14 were confirmed (two of them, C1 and P1, share one root cause) and 4 were refuted.
- **Fixed, with tests:**
  - C1/P1: no write timeout, and an unbounded final flush.
  - C2: retry by waiting for the user to return.
  - C3: the test cleanup race.
  - C5: base-rule keys stopping an experiment.
  - P4: the "live split" counter counted requests.
  - P5: refresh failures were invisible.
  - P6: an explicit 0 meant "default".
  - S1: an empty arm crashed the analysis.
  - S2: an unexpected variant was silently dropped.
  - S3: timestamp formats failed to parse.
  - P7: a misleading data-file header.
- **Refuted:**
  - S4: commit-message wording; the closed forms hold for every df from 1 to 99.
  - P2: the shutdown order is correct by Spring's lifecycle.
  - P3: changing weights mid-test is a documented operator rule; it is listed below.
  - C4: overriding a currently inactive rule is legitimate.

### Failure experiments
**F1, bucketing** (`BucketingExperiment`, 100,000 SYNTHETIC sequential IDs; [data](data/phase-6-bucketing-2026-11-24.csv)).
| Measure | `String.hashCode` | Murmur3 (ours) |
|---|---|---|
| Uniformity over 100 buckets, chi2 (df 99) | 3.232: far too even, lower-tail probability 9.95e-55 | 86.788, p = 0.80 (looks random) |
| Max treatment-share deviation from 0.5 per block of 10,000 consecutive IDs | 0.0012 | 0.0113 (normal sampling noise) |
| Same arm in two experiments (independent = 0.5) | **0.97992** | 0.49952 |

Why hashCode fails: `h(s + "a")` and `h(s + "b")` differ by exactly 1, so the buckets differ by 1 and users switch arm
only at the boundaries. Every experiment would then test the same split of users, so their effects mix.

| Ramp step (50/50) | Ramp-stable ranges (ours): enrolled users who switched variant | Naive split of the enrolled buckets |
|---|---|---|
| 10% → 20% | 0 of 9,990 | 5,103 of 10,029 (0.509) |
| 20% → 50% | 0 of 20,095 | 9,683 of 19,712 (0.491) |
| 50% → 100% | 0 of 49,840 | 25,117 of 49,730 (0.505) |

**F2, SRM from a failure in one arm** (`ConversionSimulationExperiment -Dsim.scenario=ab-broken`, 20,000 users, seed
20261124; the treatment has the typo `"campaign-demo": {"percent": "35%"}`, which breaks pages showing `promo-sku-1`).
The faults were applied by hand and then reverted, and `git diff -- discount-service/src` was empty afterwards:
```diff
# R1 = both changes; R2 = only the first one
- validateOverrides(experiment, currentRules);                         // ExperimentCatalog.loadNow
+ // FAULT (temporary, F2): validateOverrides(experiment, currentRules);
- assignment.ifPresent(a -> experiments.recordExposure(...));          // EvaluationService, before the rules...
+ assignment.ifPresent(a -> experiments.recordExposure(...));          // ...moved after the item loop
```
| Run | Treatment HTTP errors | Exposure rows (control / treatment) | SRM | Comparison |
|---|---|---|---|---|
| R1: no validation, exposure after evaluation | 999 (every deal-seeker) | 10,016 / **8,985** of 9,984 | chi2 55.942, **p = 7.46e-14**, exit 2 | +0.0116, p = 0.0117, "significant" but flagged NOT TRUSTWORTHY |
| R2: no validation, exposure at assignment | 999 | 10,016 / 9,984 | p = 0.821 | +0.0055, p = 0.208: the honest effect of the treatment as deployed (model: +0.0045) |
| Final code | 0 | 0 / 0 | not served | `experiments.invalid` = 1; users get normal prices |

What R1 shows: the deal-seekers silently left the treatment arm, so its rate was measured on a different population.
The z-test alone would have called a broken treatment a +10.8% win. The SRM check is what caught it. Intent-to-treat
logging (R2) keeps the arms comparable, so the bug shows up as an error rate instead. Validation stops it before any user sees it.

**Through the real system** (final code; the `code` column of the [data](data/phase-6-conversion-sim-2026-11-24.csv) was added by hand to mark the fault runs;
[reports](data/phase-6-analysis-reports-2026-11-24.txt)):
| Scenario | control | treatment | SRM p | Difference, 95% CI, p |
|---|---|---|---|---|
| `ab` (20% vs 25%) | 1,072 / 10,060 = 10.66% | 1,197 / 9,940 = 12.04% | 0.396 | +0.0139, [+0.0051, +0.0227], p = 0.002 (model: +0.0135) |
| `aa` (identical arms) | 1,037 / 9,924 = 10.45% | 1,081 / 10,076 = 10.73% | 0.282 | +0.0028, [−0.0057, +0.0113], p = 0.521 |

`ab` was run three times (twice before the review fixes, once after) with identical assignments, conversions and counts.

Other failure tests that pass (run by `mvn -B verify`):
- 4 logger instances racing on one user → 1 row, and the first write wins.
- 32 threads × 5 views × 1,000 users → exactly 1,000 rows.
- An exposure for a deleted experiment fails alone, without losing the rest of its batch.
- An insert held 10 s by a `pg_sleep` trigger is cancelled after the 1 s timeout, then written later with its original timestamp.
- A write that ignores interrupts does not block shutdown: with a 500 ms deadline, `stop()` returns in 0.4-1.5 s (the asserted range).
- 9 kinds of invalid definition are refused.
- An invalid experiment falls back to normal prices with no errors.

### Measurements
Apple M4 (10 cores, 16 GB), Docker Desktop 8 GB, Python 3.9.6, 2026-11-24. All SYNTHETIC.
- **Calibration** (`python3 -m unittest discover -s discount-service/analysis -v`):
  - A/A: 95 of 2,000 flagged at α = 0.05 (0.0475; n = 2,000 per arm).
  - Power: 369 of 400 = 0.922 simulated, against 0.929 from the normal approximation (10,000 per arm, 10.0% vs 11.5%).
  - SRM false alarms: 1 of 2,000 at p < 0.001.
- **Simulator wall time** (not a benchmark; a single laptop, Docker networking): 20,000 users over HTTP with 16 client
  threads took 10.3-16.2 s across 9 runs (`elapsed_ms` in the data; the 16.2 s run is R1). No dropped or failed exposures in any run.
- **Evaluate latency cost of experiments:** [TBD], Phase 8. Functionally, the warm path does no experiment I/O (`EvaluateIoBudgetIT`).
- **Tests at the end of the phase:** 129 unit + 75 integration (`mvn -B verify`, 1:01 min), plus 18 Python tests.

### Where it differs from production
A laptop, synthetic users and orders, one PostgreSQL, and no real traffic. The gaps are:
- **One experiment at a time, by index.** Production runs many experiments in mutually exclusive layers (or
  namespaces), each with its own salt.
- **No admin API.** Experiments are started and stopped by SQL, and nothing enforces that weights stay unchanged or
  that traffic only goes up. Changing either reassigns users, and the analysis cannot detect it, because the primary
  key keeps only the first exposure.
- **Convergence window.** For up to `refresh-after` (30 s) after a start, stop or ramp, instances disagree, so a user
  routed across instances can see both prices.
- **Untriggered exposure.** A user is exposed whenever they are assigned, even if the variant could not change their
  page (a GOLD buyer in a first-order test). That dilutes the effect. Production logs "triggered" exposures, with the
  same counterfactual condition in every arm.
- **No guardrail metrics per variant.** There are no error rates or latency per variant; F2's 10% error rate was visible
  only in the simulator.
- **Fixed-horizon analysis only.** The test is not safe to peek at repeatedly (no sequential testing), it does not
  correct for several treatment arms, it reports no revenue or margin metric, and it does no variance reduction (CUPED).
- **No production export.** Exposures and orders reach the script as CSV files produced by the simulator; production
  would query a warehouse.
- **Losses.** Exposures still queued on a SIGKILL are lost. Dropped and given-up exposures are counted, but they can
  still be biased. The in-JVM dedupe is per instance (100,000 pairs, 1 h).
- **Partitions not tested.** The pgjdbc `socketTimeout` (30 s) is configured but not exercised. Whether it ends a
  silent network partition here is [UNVERIFIED].
- **Overriding an inactive rule.** An override of a currently disabled or out-of-window rule is accepted (by design),
  and that variant then equals control until the rule is active.

### Defend it
1. **Why hash-based bucketing instead of storing a random assignment?**
   - No lookup on the hot path, and no assignment table to keep consistent across instances.
   - The answer is the same everywhere, including in the analysis.
   - Ramping is free.
   - A stored assignment needs a write per new user and a read per request, plus a plan for what happens when the store is down.
2. **Why Murmur3, and why the experiment ID in the key?** A good hash makes buckets look random and independent between
   experiments. With `String.hashCode`, 98% of users landed in the same arm of two experiments, so every experiment
   would test the same group of users.
3. **What happens when you ramp from 10% to 50%?** Nobody already enrolled switches. Each variant owns a range that
   only grows. The naive split moved about half of the enrolled users at every step, and each of those users would
   have seen both prices.
4. **What is SRM and why check it first?** The observed split must match the configured one. If it doesn't,
   something removed users unevenly: a bug, bots, or logging that depends on the variant. Then the arms are different
   populations, and no conversion number can be trusted. In F2 the z-test said "+10.8%, significant" for a broken
   treatment, and SRM (p = 7e-14) caught it.
5. **Why log the exposure before evaluating?** That is intent to treat: whoever was assigned is counted, even if their
   request then fails. Failures become a visible error rate in one arm, instead of silently changing who is in it.
6. **How is the exposure deduplicated without slowing the read path?** There are two layers:
   - an in-memory set skips repeat views;
   - the primary key with `ON CONFLICT DO NOTHING` is the real guarantee, across instances.

   Writes are batched in the background. A failed batch is retried with its original timestamp, and every loss is counted.
7. **Pooled or unpooled standard error?** Pooled for the test, which assumes no difference. Unpooled for the
   confidence interval of the difference, which must not assume it away. The implementation was calibrated by
   simulation: 4.75% false positives at α = 5%, and power 0.92 against 0.93 from theory.

Easy to get wrong:
1. `Math.abs(hash) % 100`.
2. Splitting the enrolled buckets by weight, so every ramp reshuffles users.
3. Logging the exposure only after a successful response.
4. Comparing SRM against the nominal weights instead of the effective split.
5. Forgetting that one-argument `hash32x86` has a non-zero seed.

---

## Initiative 1, Phase 7: Rollout machinery

### What we built
The tools to move the evaluate read path from an old implementation to a new one safely: a flag table, a percentage
ramp, a slow "legacy" path, and a shadow mode that counts disagreements. Key files:
- `db/migration/V6__feature_flags.sql`: the `feature_flags` table (`flag_key`, `rollout_pct` 0-100, `shadow`,
  `updated_at`), seeded with `precomputed-read-path` at 100%. `V7__feature_flags_updated_at.sql` adds a trigger that
  sets `updated_at` on every UPDATE.
- `rollout/Flag`, `FlagState`: every flag the code reads, with its fallback; `includes(user)` is
  `bucket(userId, flagKey) < rollout_pct`, the Phase 6 Murmur3 bucketing with the flag key as the salt.
- `rollout/FeatureFlags`, `FeatureFlagRepository`, `RolloutProperties`: all flags in one JVM cache entry
  (Caffeine, `refreshAfterWrite` 5 s).
- `rollout/ReadPathRouter`: per request, PRECOMPUTED, LEGACY or LEGACY_WITH_SHADOW.
- `legacy/OrderServiceClient`, `LegacyEntitlementReader`, `OrderHistory`, `LegacyProperties`, `LegacyConfig`,
  `LegacyLookupException`: the legacy path. It asks the order service for the user's orders on every request and
  derives the entitlement from them, with timeouts (200 ms connect, 500 ms read), no retries, and a bulkhead of 50
  calls in flight. Any failure is a 503 problem-details response.
- `legacy/SimulatedOrderService`: a SIMULATED, deliberately slow order service (JDK `HttpServer` on its own port,
  80 ms + 0-40 ms per call, a configurable failure rate). It is on in tests and in the `local` profile only.
- `rollout/ShadowComparator`: for legacy-served users, computes the precomputed answer in the background (2 threads,
  a queue of 1,000) and counts disagreements.
- `api/EvaluationService`: routes each request, and submits the shadow comparison after the response is computed.
- Metrics:
  - `discount.evaluate{path=precomputed|legacy}`: latency per path.
  - `legacy.order.service{outcome}`: the outbound call, including `rejected` by the bulkhead; plus Boot's
    `http.client.requests`.
  - `discount.shadow.comparisons`, `discount.shadow.mismatch{reason,cause}` (Prometheus:
    `discount_shadow_mismatch_total`), `discount.shadow.skipped`, `discount.shadow.errors`.
  - `feature.flags.age`, `feature.flags.rollout.pct{flag}`, `feature.flags.shadow{flag}`, `feature.flags.load.failures`.
- Test-only: `RolloutRehearsalExperiment` (shadow → canary → degraded dependency → kill switch), `LegacyBulkheadIT`
  (the slow-dependency failure experiment), and the `Flags` test helper. Raw data is in `docs/data/phase-7-*`.

### Why it exists
Phases 2-6 built the precomputed read path. In a real company it would replace a path that already serves every page
view: here, a "legacy" path that asks the order service "has this user ordered before?" on each request. Switching
all traffic at once is how outages happen. The new path can be wrong (a different definition of "first order", a
lagging consumer) or slow in ways no test showed. A rollout has to answer three questions before each user is moved:
1. **Would the new path give the same answer?** Shadow mode runs it on real traffic without serving it.
2. **Does it hold up for real users?** A canary serves it to 1%, then 5%, 25%, 50%, 100%, chosen by hash, so the
   same user always gets the same path.
3. **Can we undo it in seconds?** The kill switch is a row update, not a deploy.

The plan's "legacy" path also gives a second lesson: a slow synchronous dependency on the hot path, and what it does to
everything else on the same instance (F1).

### How it works
**Flags.** One table, one row per flag. A rollout step is `UPDATE feature_flags SET rollout_pct = 25 WHERE flag_key =
'precomputed-read-path'`.
- **Cache.** All flags load in one query into one Caffeine entry with `refreshAfterWrite` (5 s). There is no database
  call per request. After 5 s, the next request still gets the cached value and triggers a background reload; the
  requests after that reload see the change.
- **Kill-switch delay.** For each instance it is: the rest of the 5 s since its last load, plus the gap until its
  next request, plus one reload. That is about 5 s on a busy instance. It is not a hard bound: an idle instance serves
  its first request after a long gap with the old flags (`FeatureFlagsTest` shows this).
- **Fallback.** If a flag's row is missing, or the first load ever fails, the flag's fallback is used. The fallback is
  the path production runs today (precomputed at 100%), never "off": deleting a row must not move all traffic.
- **Outage.** A failed reload keeps the last loaded flags (`feature.flags.load.failures`, and `feature.flags.age`
  grows). With nothing loaded yet, a failed load costs one attempt per interval, not one per request. The log has one
  line when loading starts failing and one when it recovers, and one line for each flag change.
- **What each instance applies.** `feature.flags.rollout.pct{flag}` and `feature.flags.shadow{flag}` show the values
  the instance is using, so a dashboard shows when every instance has picked up a change.

**Percentage ramp.** A user is in the rollout if `murmur3(userId + "|" + flagKey) mod 100 < rollout_pct`.
- **Sticky.** The same user gets the same path on every request and every instance, with no stored assignment. With a
  random draw per request, a user would see two prices on two page views.
- **Monotonic.** Raising the percentage only adds users; nobody switches back during a ramp. Setting 0 removes everyone.
- **Independent of experiments.** The flag key is the salt, so rollout membership says nothing about a user's
  experiment arm. `FlagStateTest` checks this: the overlap with an independent 50% arm is within the range expected
  by chance.

**Routing** (`ReadPathRouter`, per request):
| `rollout_pct`, `shadow` | user in the rollout | user not in the rollout |
|---|---|---|
| any, `false` | PRECOMPUTED | LEGACY |
| any, `true` | PRECOMPUTED | LEGACY_WITH_SHADOW |

Rules, the experiment variant and pricing are shared by both paths. Only the entitlement lookup differs.

**Legacy path.** `GET /users/{id}/orders` on the order service, then the legacy definition: **every order counts**.
That is the old definition on purpose. ADR 0001 (Phase 1) does not count CANCELLED orders or unlinked guest orders, so
the two paths are expected to disagree for those users.
- **Timeouts.** 200 ms to connect and 500 ms to read, on the JDK `HttpClient`. A page view cannot wait longer.
- **No retries.** A retry doubles the wait on a page view and adds load to a dependency that is already struggling.
  The page (the client) can retry.
- **Bulkhead.** At most 50 order-service calls in flight per instance (`max-concurrent`). Call 51 is refused at once
  with a 503 (`outcome=rejected`) instead of holding a Tomcat thread. Without it, a slow order service took every
  thread, and precomputed users waited too (F1).
- **Failure.** Any failure (timeout, 5xx, bad body, refused connection, bulkhead full) becomes a
  `LegacyLookupException`, a 503 problem-details response, and a timed `outcome=error` or `rejected`.
- **Configuration.** The base URL must be an absolute http(s) URL with a host, checked at startup. If no order
  service is configured at all, the app still starts (with a WARN), and only legacy-routed requests fail. At the
  default 100% precomputed, none are.
- **Correlation.** The request's correlation ID is sent as `X-Correlation-Id`, so one page view can be followed into
  the order service's logs.

**Shadow** (`ShadowComparator`), only for LEGACY_WITH_SHADOW requests:
1. The legacy reader reads the order history once and returns two entitlements: `served` (every order counts, the
   one used for the response) and `current` (the same history under ADR 0001).
2. After the response is computed, the comparison goes to a bounded pool (2 threads, queue 1,000). If the queue is
   full, it is skipped and counted (`discount.shadow.skipped`). The request is never slowed down by it.
3. In the background, the shadow looks up the precomputed entitlement (Redis, then PostgreSQL: cache-aside, so it
   also fills Redis) and prices the page with it.
4. **Reason** (`reason`): `first_order` if the two entitlements differ on first-order status, else `repeat_tier` if
   they differ on tier, else `price` if only the prices differ. An entitlement disagreement counts as a mismatch even
   when this page's prices happen to be equal (a campaign that covers every item can hide it). `price` alone should
   never happen, because both paths share rules and pricing; it is an invariant check.
5. **Cause** (`cause`): `definition` if the precomputed entitlement equals `current`, meaning the difference is fully
   explained by ADR 0001. Otherwise `unexpected`: the precomputed side disagrees with what its own definition says
   about this history. That is a bug, or a consumer that has not caught up with the newest order.
6. All five series (`first_order` and `repeat_tier` × `definition` and `unexpected`, plus `price/unexpected`) are
   registered at 0 at startup. Prometheus `increase()` needs a sample before the first increment, or it misses it.
7. The comparison is counted last (`discount.shadow.comparisons`), after any mismatch. A reader that waits for the
   comparison count therefore never sees it before the mismatch.
8. Mismatch logs are capped at 10 per second.

**The rollout, as a runbook** (each step is one UPDATE; watch the metrics between steps):
1. `rollout_pct = 0, shadow = true`. Everyone is served by legacy. Read `discount_shadow_mismatch_total` by `cause`:
   `definition` is the expected change, and `unexpected` must be explained before going on.
2. Canary `1 → 5 → 25 → 50 → 100`. Watch `discount_evaluate_seconds{path}` and the error rates of both paths, and
   check that `feature_flags_rollout_pct` has changed on every instance.
3. Rollback at any step: `rollout_pct = 0`.
4. At 100%, turn the shadow off. Legacy and the order-service dependency can then be removed.

### Decisions and alternatives we rejected
| Decision | Alternatives | Reason |
|---|---|---|
| **No new dependency**: Spring `RestClient` on the JDK `HttpClient`, JDK `HttpServer` for the simulator, Caffeine and commons-codec already in use | Resilience4j; WireMock; a flag service (Unleash, LaunchDarkly) | A semaphore and two timeouts are all the plan needs; the simulator must be slow on demand from a test; a flag service is not in the plan |
| Flags in a PostgreSQL table, cached 5 s in the JVM | Config file or env var; read the table per request; push changes (LISTEN/NOTIFY, Kafka) | No redeploy to change a flag; no database call per request; push is faster but adds a moving part, and 5 s is enough for a manual rollout |
| V6 seeded at 100% precomputed | Seed at 0% (the "real" starting point of a migration) | Precomputed is what Phases 2-6 already run, so every earlier test and the local demo keep their behaviour; the rehearsal sets 0% itself |
| Fallback = the current production path | Fallback = "off" (0%) | Deleting a row, or a cold start during a database outage, must not move all traffic to another code path |
| A failed load returns the last loaded flags, one attempt per interval | Throw; retry on every request | A database blip must not fail page views, and a cold outage must not add a database call to every request |
| Hash ramp with the flag key as salt | Random per request; the experiment's bucket | Sticky and monotonic; independent of any experiment |
| Legacy definition differs from ADR 0001 on purpose | Make legacy follow ADR 0001 | A real migration changes behaviour; the shadow must show the expected difference and still find the unexpected one |
| 200 ms connect, 500 ms read, **no retries** | Longer timeouts; retry once | A page view's budget; a retry doubles the wait and the load on a struggling dependency |
| Bulkhead of 50 per instance (semaphore, `tryAcquire`, fail fast) | No limit (the first version); a queue; a separate thread pool | Without it a slow dependency took every Tomcat thread (F1); waiting in a queue would only move the stall |
| No circuit breaker | Resilience4j circuit breaker | Not in the plan; the bulkhead bounds the damage; listed under production gaps |
| Missing order service = 503 on legacy requests, a WARN at startup | Fail startup | The default (100% precomputed) never calls it; production instances without one must still start |
| Shadow only for legacy-served users | Also shadow legacy for precomputed users (reverse shadow) | The plan's shadow serves legacy; a reverse shadow during the canary would call the slow order service for users who no longer need it |
| Asynchronous, bounded shadow (2 threads, 1,000 queue, skip and count) | Synchronous comparison; an unbounded pool | The shadow must never slow down or fail the served request |
| Mismatch = entitlement disagreement; price only as an invariant | Compare prices (the first version) | A campaign covering the page hid entitlement disagreements (review) |
| `cause=definition\|unexpected` from the same order history | One mismatch count | Otherwise the expected definition change buries a real bug |
| Counters registered at 0 at startup | Create on first use (the first version) | Prometheus `increase()` misses the first increment of a new series |
| `updated_at` set by a trigger (V7) | Rely on the application to set it | An operator's plain UPDATE is the rollout step; it must leave a timestamp |

### Wrong assumptions and what actually happened
| Assumed | What was true |
|---|---|
| Comparing prices is enough to compare the two paths | A campaign that covers every item makes the prices equal while the entitlements differ; the disagreement was invisible (review, fixed in dc2983f) |
| A mismatch counter is fine if created on first use | Prometheus `increase()` needs a sample before the first increment, so the first mismatch of each kind was lost from rate graphs |
| The read timeout bounds legacy latency | Only once a thread is running the call. Without a bulkhead, requests queued for Tomcat threads and legacy answers came back at 549 / 1,066 / 1,577 ms, and a precomputed request waited 1,429 ms (F1) |
| The kill switch takes "under 5 s" | That was true in the first rehearsal by construction (the change landed after a load). The delay depends on where in the refresh window the change lands, and on the next request; an idle instance serves its first request with old flags |
| `updated_at DEFAULT now()` records changes | Only on INSERT; an UPDATE left the old timestamp |
| A client-side bucket calculation shows the served split | It is a prediction from the same function the server uses; the rehearsal now reads the server's `discount.evaluate{path}` counts |
| A test that changes the salt proves the salt matters | The first version compared two salts with each other; the test now checks membership equals the bucket of the flag key, and independence from an experiment arm |
| Run 1 of the rehearsal can be cited | Its CSV was overwritten by run 2, so its figures are [UNVERIFIED] |

### Errors and problems faced
| Error (verbatim) | Command | Root cause | Fix | Verified by |
|---|---|---|---|---|
| `FeatureFlagsTest.aChangeIsSeenAfterTheRefreshInterval:56 » ConcurrentModification` | `mvn -B verify -pl discount-service -Dtest='FlagStateTest,FeatureFlagsTest' ... -Dit.test=FeatureFlagsIT` | Running a queued Caffeine refresh enqueues follow-up maintenance into the same list; Phase 3's `CachedRuleCatalogTest` already drains a copy until empty, and I had not reused that | The same drain loop | 10/0 + 3/0 |
| `LegacyBulkheadIT.aSlowOrderServiceDoesNotStallPrecomputedUsers:116 Expecting actual: ...` | `mvn -B verify -pl discount-service -Dtest=NONE -Dit.test=LegacyBulkheadIT -Dbulkhead.max=1000 -Dsurefire.failIfNoSpecifiedTests=false` | Intended: the bulkhead disabled for the "before" run (F1) | Bulkhead of 4 in the test, 50 in config | the same command without `-Dbulkhead.max`: passes |
| `RolloutRehearsalExperiment.rehearse:90->runPhase:184 » Execution java.net.http.HttpTimeoutException: request timed out`, and `QueryTimeoutException: Redis command timed out` | `mvn -B verify -pl discount-service -Dtest=FlagStateTest -Dit.test=RolloutRehearsalExperiment -Dsurefire.failIfNoSpecifiedTests=false` | Not the code: `pmset -g log` shows `Entering Sleep state due to 'Idle Sleep' ... Using Batt (Charge:4%)` at 20:53:22 and `Wake from Deep Idle` at 20:58:52; the app's logs stop at 20:53:24 and resume at 20:58:52 | Re-run under `caffeinate -i` | the run in Measurements |
| `(eval):4: no such file or directory: docker compose -f infra/docker-compose.yml exec -T postgres psql ...` | the local demo, with the psql command kept in a shell variable `$C` | zsh does not split an unquoted variable into words, so it ran the whole string as one program name; my mistake, not the app's | The command written out in full (as in Start here) | `UPDATE 1` |

The adversarial review (workflow `wf_484d0fa9-856`: 3 reviewers, then one skeptic per finding) found 23 issues; 17
were confirmed and 6 refuted.
- **Fixed, with tests** (dc2983f, 5f9b1b5, 3c1df3b, db27a0d):
  - The shadow counted only price differences, and could not tell the expected definition change from a bug.
  - Mismatch counters were created lazily, and comparisons were counted before mismatches (a test race).
  - The legacy call had no concurrency limit (F1).
  - A base URL without a scheme gave a 500, not a 503.
  - No correlation ID and no `http.client.requests` on the outbound call.
  - Flags had no age or value gauge, and a cold failed load retried on every request.
  - `updated_at` never changed on UPDATE.
  - The kill-switch "< 5 s" was by construction, not a bound.
  - The shadow warms Redis, contrary to its Javadoc ("no side effects").
  - A salt test that compared the code with itself.
  - The rehearsal's "served" split was a client-side prediction.
  - The run-1 figures and "198 s" had no saved evidence.
- **Refuted:**
  - rollout-validity-4, "the rehearsal's prediction is circular": the prediction uses the generator's own order
    lists and the tier function, not the service's precomputation, and `FirstOrderPolicy` is not on the consumer path.
  - rollout-validity-6, "an invalidate during an outage silently undoes a rollback": nothing in the main code calls
    `invalidate()`. It is fixed anyway, since a load now returns the last loaded flags.
  - prod-docs-5, "the served split is not observed": a wrong split would have shown in the comparison and mismatch
    counts. It is observed anyway now.
  - code-concurrency-3, "the exposure is recorded too early": recording it before rule evaluation is the intent-to-treat
    rule from Phase 6.
  - code-concurrency-4, "the cold-load Javadoc is wrong": the answer is never wrong, it is the fallback.
  - code-concurrency-6, "no `Retry-After`, and a WARN per 503": `Retry-After` is optional (RFC 9110), and the log
    volume follows the request rate.

### Failure experiments
**F1, a slow dependency without a bulkhead** (`LegacyBulkheadIT`, 2026-11-25, Apple M4; Tomcat limited to 8 threads,
order service answering after 2 s, read timeout 500 ms; 24 concurrent legacy requests, then 8 sequential precomputed
ones; command `mvn -B verify -pl discount-service -Dtest=NONE -Dit.test=LegacyBulkheadIT [-Dbulkhead.max=1000]
-Dsurefire.failIfNoSpecifiedTests=false`):
| | Before: no limit (`-Dbulkhead.max=1000`) | After: bulkhead of 4 |
|---|---|---|
| Precomputed latency (8 sequential requests) | `[1429, 3, 2, 2, 2, 2, 2, 2]` ms | `[5, 4, 3, 3, 2, 2, 2, 2]` ms |
| Legacy responses (24) | all 503, in three waves of 8: 549 / 1,064-1,067 / 1,575-1,578 ms | all 503: 20 rejected in 15-21 ms, 4 cut by the read timeout at 523 ms |
| Rejected by the bulkhead | 0 | 20 |

What it shows: the 500 ms timeout only starts once a thread runs the call. Without a limit, legacy requests take
every thread, the rest queue, and a precomputed user who needs no dependency waits 1.4 s behind them. The bulkhead
turns the excess into fast 503s, and the precomputed path stays at a few milliseconds.

**F2, the order service failing during the canary** (the rehearsal's `degraded-order-service` phase: rollout 25%,
shadow on, 30% of order-service calls answered with 503; same run as the Measurements below):
| | Legacy-served (3,742) | Precomputed-served (1,258) |
|---|---|---|
| Non-200 responses | 1,124 (30.0%) | 0 |
| Latency p50 / p99 (client-side) | 104.5 / 126.0 ms | 1.1 / 3.8 ms |
| Shadow comparisons | 2,618 (= 3,742 − 1,124) | – |
| Shadow mismatches | 296, against 421 predicted for all legacy-served users | – |

What it shows: the dependency's failure reaches only the users still on the path that uses it. It also shows a blind
spot: a failed legacy answer is not compared, so during the incident the shadow measured 70% of its users (296 / 421 =
0.703, close to the 70% success rate). A falling mismatch count during an incident is not good news.

**F3, the kill switch** (the rehearsal's last phase). Each time: flags freshly loaded at 100%, wait a given offset,
then `UPDATE feature_flags SET rollout_pct = 0` by plain SQL with no cache invalidation, as an operator would. A probe
request is sent every 50 ms until one is served by legacy (the order service's call count goes up).
| Change landed after the last load | Seconds until legacy | Probes |
|---|---|---|
| 0 ms | 5.171 | 91 |
| 700 ms | 4.495 | 79 |
| 1,400 ms | 3.806 | 66 |
| 2,100 ms | 3.073 | 54 |
| 4,200 ms | 0.950 | 16 |

The delay is about `5 s − offset + 0.17 s`: the rest of the refresh window, then one request that triggers the reload
and is still served the old value, then the reload. A change just after a load took 5.171 s, longer than the 5 s
setting. So the 5 s is not a bound. The first rehearsal reported "always under 5 s" only because its changes happened
to land after a load. For an idle instance, the delay is as long as the gap until its next request.

### Measurements
**Rollout rehearsal** (`caffeinate -i mvn -B verify -pl discount-service -Dtest=NONE
-Dsurefire.failIfNoSpecifiedTests=false -Dit.test=RolloutRehearsalExperiment`; 2026-11-25 22:57 IST, Apple M4, 10
cores, 16 GB, Docker Desktop 8 GB, on battery with sleep blocked; 5,000 SYNTHETIC users, SIMULATED order service 80 ms
+ 0-40 ms, 16 client threads, a page of 40 items; the test took 208.9 s, and its CSV spans 196.9 s;
[data](data/phase-7-rollout-rehearsal-2026-11-25.csv)).

The population: 2,058 new, 2,006 consistent, 372 cancelled-only, 79 unlinked guests, 485 lagging. The generator
predicts 576 disagreements: 451 `definition` (cancelled-only and guests) and 125 `unexpected` (lagging users whose
newest order changes their first-order status or tier).
| Rollout | Served by precomputed (server count = bucket prediction) | Shadow comparisons | Mismatches (predicted) | definition / unexpected | Precomputed p50 / p99 | Legacy p50 / p99 |
|---|---|---|---|---|---|---|
| 0% (shadow) | 0 | 5,000 | 576 (576) | 451 / 125 | – | 105.8 / 137.0 ms |
| 1% | 47 | 4,953 | 571 (571) | 447 / 124 | 1.3 / 3.7 ms | 104.9 / 125.7 ms |
| 5% | 256 | 4,744 | 545 (545) | 424 / 121 | 1.4 / 6.8 ms | 104.8 / 131.3 ms |
| 25% | 1,258 | 3,742 | 421 (421) | 324 / 97 | 1.2 / 4.4 ms | 104.3 / 125.9 ms |
| 50% | 2,461 | 2,539 | 299 (299) | 226 / 73 | 0.9 / 3.6 ms | 104.2 / 125.6 ms |
| 100% | 5,000 | 0 | 0 (0) | 0 / 0 | 1.6 / 4.2 ms | – |

- **By reason** at 0%: `first_order/definition` 451, `first_order/unexpected` 38, `repeat_tier/unexpected` 87,
  `repeat_tier/definition` 0, `price/unexpected` 0. Every step had 0 skipped, 0 shadow errors, and 0 non-200 responses on either path (F2 excepted).
- **The counts are exact,** not close. Every disagreement the generator planted was counted, with the right cause,
  and no other. The served split read from the server's `discount.evaluate{path}` counts equals the bucket prediction
  at every step (`matches_prediction=true`).
- **Latency** is client-side over loopback HTTP, so it includes the HTTP stack on both ends. Legacy is about 105 ms
  because of the simulator's 80-120 ms; precomputed is about 1 ms with a warm Redis.
- **Earlier evidence.** The pre-review code's second run (2026-11-24, [data](data/phase-7-rollout-rehearsal-2026-11-24.csv),
  CSV span 186.9 s) gave the same mismatch and served counts. It compared prices, but on this page nothing hides an
  entitlement difference, so the counts agree. Its first run's figures were not saved and are [UNVERIFIED]. The
  "198 s" recorded for both runs is also [UNVERIFIED].

**Bulkhead:** see F1.

**Local demo** (Start here, 2026-11-25): a legacy-served request took 146 ms against the simulator, and a precomputed one
took 10 ms (`curl` `time_total`, one request each, not a benchmark).

**Tests at the end of the phase:** 166 unit + 88 integration (`mvn -B verify`, 1:19 min, finished 2026-11-25 23:02
IST), plus 18 Python tests. The experiments (`*Experiment`) are not part of this count.

### Where it differs from production
A laptop, a SIMULATED order service, SYNTHETIC users and orders, one instance. The gaps are:
- **No flag admin API or audit.** Flags change by SQL; `updated_at` is the only record. Nothing says who changed a
  flag or why, and nothing prevents a jump from 5% to 50%.
- **No automatic canary analysis or rollback.** A person reads the metrics and decides. Production compares the canary
  with the baseline automatically and rolls back on a breach.
- **The kill switch needs PostgreSQL** and takes about 5 s per instance, with no hard bound. During a database outage
  instances keep their last flags and cannot be switched. Production flag systems push changes and keep a local copy.
- **No reverse shadow during the canary.** Users already moved to the new path are not compared with legacy any more.
- **The shadow only compares successful legacy answers.** When the order service fails, those users are not compared
  (F2), so the mismatch rate is measured on a biased sample during an incident.
- **The shadow warms Redis.** Its cache-aside lookup fills Redis for legacy-served users, so when they move to the new
  path their first request is already warm. Canary latency is therefore a warm-cache number.
- **`cause=unexpected` includes consumer lag.** A user whose newest order has not reached the entitlement yet looks
  like a bug. Production would compare versions or timestamps to separate the two.
- **No circuit breaker.** A dead order service still costs every legacy request up to the read timeout; the bulkhead
  only limits how many wait at once.
- **A simulated dependency, measured on loopback.** The latencies are client-side over loopback HTTP on one laptop,
  with an in-process simulator whose latency is set by the test. They show the shape (two orders of magnitude between
  the paths), not production numbers.
- **One instance.** Instances converging on a flag change was not tested with several JVMs; the per-instance gauges
  exist for that.

### Defend it
1. **Why a flag table with a 5 s cache, instead of a config file or a flag service?** A config file needs a deploy to
   change, which defeats a kill switch. A per-request read puts the database on the hot path. A 5 s cache is one
   query per instance per 5 s. A flag service (or pushing changes) is faster and audited, and is the production version.
2. **Why hash users into the rollout instead of a random draw per request?** The same user must get the same path on
   every page view and every instance, or they see two prices. The hash is sticky without a stored assignment, and
   raising the percentage only adds users.
3. **What does shadow mode tell you that tests don't?** How the new path answers on real users' real data. Here it
   found exactly the users the definition change affects, and separated them (`cause=definition`) from users where the
   precomputed data disagreed with its own definition (`cause=unexpected`).
4. **Why are most mismatches fine?** Legacy counts every order; ADR 0001 does not count cancelled or unlinked guest
   orders. The shadow re-reads the same history under ADR 0001; if the precomputed answer matches that, the difference
   is the intended change. Only `unexpected` needs investigating.
5. **Why does the legacy call have timeouts and a bulkhead but no retry?** A page view cannot wait. A retry doubles the
   latency and the load on a dependency that is already slow. Without a bulkhead, a slow dependency took every thread,
   and users who never call it waited 1.4 s (F1).
6. **How fast is the kill switch, and why not instant?** About 5 s per instance: the cache's refresh interval, plus
   the next request, plus a reload. Measured from 0.95 s to 5.17 s, depending on where in the window the change landed (F3).
   It is a pull model. Push (LISTEN/NOTIFY, a flag service) would make it near-instant.
7. **Why is the fallback "100% precomputed" and not "off"?** The fallback is used when a row is missing or flags never
   loaded. It must be the path production runs today, or a deleted row or a cold start during an outage would move all
   traffic to another code path.

Easy to get wrong:
1. A random draw per request instead of a sticky hash.
2. Comparing prices instead of entitlements.
3. Creating counters on first use, so dashboards miss the first mismatch.
4. Retrying a slow dependency on the read path.
5. Believing a read timeout limits latency when threads are the bottleneck.
6. A fallback of "off".
7. Treating `refreshAfterWrite` as a hard bound.

---

## Initiative 1, Phase 8: Load testing and tuning

> WORK IN PROGRESS (started 2026-11-25). Notes are added as things happen; the final section replaces this block.

Planned steps: (1) Dockerfile and a Compose `load` profile (the app under CPU and memory limits, Prometheus, Grafana,
k6 from the official image on the same network); (2) a synthetic seed and k6 scripts (40 products per call, Zipf user
IDs); (3) baseline; (4) find the bottleneck with metrics, fix it, before/after per change; (5) CI with a coverage
floor; (6) adversarial review; (7) docs and the Initiative 1 retrospective.

Notes so far:
- k6 is not installed on the host. It runs from the pinned `grafana/k6:1.3.0` image instead, on the Compose network, so
  load does not go through Docker Desktop's host port proxy. Images checked by `docker pull` on 2026-11-25:
  `grafana/k6:1.3.0`, `prom/prometheus:v3.5.0`, `grafana/grafana:12.1.0`, `eclipse-temurin:21.0.8_9-jre-noble`.
- `pmset -g custom` shows `lowpowermode 1` on both battery and AC: macOS Low Power Mode throttles the CPU. No
  measurement is taken until it is off (it would make every number, and every before/after, unrepresentative).
- Understand pass (workflow `wf_d1896860-8e7`: 4 readers + a critic). Suspects, NOT measured: the single-flight Caffeine
  layer keeps nothing (`expireAfterWrite(ZERO)`, so a Redis GET per request, also for Zipf-hot users); per item, 3
  stream sorts over the rules and a meter-registry lookup (40 per request); Hikari 10 with a 1 s acquire timeout on the
  miss path; Bean Validation's 41 regex matches. Measurement gaps found: `http.server.requests` had no buckets (no
  server p99 of the whole request), no Tomcat thread metrics, `entitlement.cache` counts loads not requests, nothing
  timed the PostgreSQL fallback; and the Compose Kafka listener only advertises `localhost`, so a container cannot use it.
- Step 1 (instruments only, added before the baseline so it includes them): `http.server.requests` buckets, Tomcat
  MBean registry, Lettuce latency buckets (`RedisMetricsConfig`), `entitlement.lookups`, `entitlement.db.load`.
  Error: `LoadMetricsIT.theBottleneckSeriesAreExported:43->send:30 expected: 200 but was: 404` on `/actuator/prometheus`
  (`mvn -B verify -pl discount-service -Dtest=NONE -Dit.test=LoadMetricsIT -Dsurefire.failIfNoSpecifiedTests=false`).
  Spring Boot tests switch metric exporters off unless the test has `@AutoConfigureObservability`
  (`DiscountControllerTest` already had it). Added; 1/1.
- Bucket resolution: Micrometer's and Lettuce's lowest histogram bucket is 1 ms by default, so sub-millisecond
  requests and Redis GETs would all land in one bucket. Lowered to 50 µs (with a 5 s top) before any baseline.
- Step 2 harness: `discount-service/Dockerfile` (layered, non-root, re-packages the Maven jar), Compose `load`
  profile (app pinned to cpuset 0-3 / 2 GB, postgres 4-5, redis 6, kafka+prometheus+grafana 7, k6 8-9), Kafka gets
  an internal listener `kafka:29092`, Redis runs without persistence and with `noeviction` at 512 MB, Prometheus
  scrapes every 5 s, a provisioned Grafana dashboard, `infra/load/{seed.sql,reset.sql,run.sh,server_stats.py}`,
  `infra/k6/{evaluate.js,lib/zipf.js,zipf-check.js}`.
  - Seed bug caught before running: `abs(hashtext(...)) % 100` would overflow on `hashtext = -2^31` (the Phase 6
    `Math.abs` trap); replaced by a bigint modulo.
  - k6's `rate` for a `{scenario:measure}` sub-metric divides by the whole test, warm-up included; the script divides
    the count by the measured window instead.
  - Zipf sampler check (`docker compose ... run --rm --no-deps k6 run /scripts/zipf-check.js`, 2,000,000 draws
    each): chi-square over 1,000 ranks z = 0.73 (s=1.0), −2.02 (s=0.8), 0.51 (s=1.2); at n = 1,000,000, s = 1.0 the
    top 1 / 10 / 100 / 1,000 / 10,000 users got 6.95 / 20.42 / 36.10 / 52.09 / 68.05% of draws (exact 6.95 / 20.35
    / 36.04 / 52.01 / 68.00%).
  - Seed (`-v n=1000000`, 4.3 s): 599,962 rows, BRONZE 299,865, SILVER 170,095, GOLD 80,250, cancelled-only 49,752;
    the other ~40% have no row (new users).
  - Smoke run, NOT a measurement (Low Power Mode on; `MODE=steady RATE=200 WARMUP=10s DURATION=20s
    infra/load/run.sh smoke-1`): 4,001 requests, 0 failed, 0 dropped; server counted 199.88/s and 0 non-2xx; every
    server series returned a value. The pipeline works end to end.
- Harness review, first attempt (workflow `wf_fce2c71e-db0`): all 3 reviewers failed with `You've hit your 5-hour
  limit · resets 1:30am (Asia/Calcutta)`, so there were no findings, which is not the same as a clean review. It was re-run on 2026-11-26.
- 2026-11-26: `pmset -g custom` shows `lowpowermode 0` on battery but still `1` on AC. Runs are taken on battery
  (the source in use); plugging in would switch to the throttled AC profile.
- Step 5 (done early, independent of measurements): JaCoCo 0.8.13 (**new build plugin**; unit + integration tests
  in one data file) and `.github/workflows/ci.yml`. Measured with `mvn -B verify` (2026-11-26, Apple M4): 167 unit + 89
  integration, line coverage 1,294 / 1,368 = 94.59%, branch 456 / 568 = 80.28%. Floor set to 0.93 lines / 0.78
  branches. Floor check: `mvn -B verify -pl discount-service -Dcoverage.line.minimum=0.99` fails with `Rule violated
  for bundle discount-service: lines covered ratio is 0.94, but expected minimum is 0.99`. The CI workflow passes
  `actionlint` 1.7.7 (0 errors; my first call used a wrong flag, `-color=never`, `invalid boolean value`) and run.sh
  passes `shellcheck` 0.10.0. The workflow has never run on GitHub (the repo has no remote): [UNVERIFIED].
- Harness review re-run (workflow `wf_fce2c71e-db0`, 2026-11-26: 3 reviewers, then one skeptic per finding): 34
  findings, 24 confirmed (3 pairs are duplicates), 10 refuted. Confirmed and fixed before any baseline:
  - run.sh measured whatever image was last built, with no record of the code. It now builds HEAD, refuses
    uncommitted code, tags the image with the commit (`org.opencontainers.image.revision`), and records the SHA,
    image ID, the JVM's actual `JAVA_TOOL_OPTIONS`, the power source, the battery level and the Low Power Mode state in every result.
  - The generator could be the limit: in the smoke run, k6 on 2 cores spent about half the CPU per request that the
    app on 4 spent. New layout: app 2 cores, k6 4 cores. A run is INVALID if k6 averages above 60% of its cores, or the
    server received more than 1% off the intended rate.
  - One run per configuration cannot separate an effect from noise: `ab.sh` interleaves A/B runs, and
    `aggregate.py` gives the median and min-max per arm. A difference counts only if the ranges do not overlap, and an A/A run
    measures the noise floor first.
  - Cache not stationary after FLUSHALL + 60 s: a pre-warm of a fixed NUMBER of requests (120,000), the same at every
    rate, and the miss ratio printed for both halves of the window.
  - Validity: k6 exit 99 mixed "SLO missed" (a result) with "dropped iterations" (not a measurement). Now each run
    prints VALID/INVALID with the reason: dropped iterations, failed checks, stopped early, stale or missing summary,
    scrape gaps, or k6 exits other than 0/99.
  - Missing series printed as 0.00 ms (now n/a). Pool and thread saturation from 5 s gauge samples (now Little's law:
    busy time per second, plus acquire mean and timeouts). Server percentiles are labelled bucket estimates; k6's
    exact percentiles are the numbers of record, and exact means come from sum/count.
  - Grafana's k6 panel showed the warm-up's cumulative p99 (k6 now exports native histograms, and the panels are filtered by testid
    and scenario). Ports bound to 127.0.0.1 (anonymous Grafana and a Prometheus write receiver were on all
    interfaces). Strict parameter parsing (`USERS=1e6` used to mean 1 user). `APP_GC` replaces the collector, because
    two collector flags stop the JVM. The docker stats sampler survives errors. Runs are refused while containers outside
    the stack are running, since those are not pinned to cores.
  - Request mix, not just user mix (computed with the query below; per user 40.00 / 4.98 / 29.99 / 17.01 / 8.03%):
    per request new 33.91%, cancelled-only 9.62%, BRONZE 32.95%, SILVER 17.45%, GOLD 6.07% (rank 1 is BRONZE, ranks 2-3
    cancelled-only). `WITH u AS (SELECT g, ((hashtext('lt-'||g)::bigint % 100)+100)%100 b FROM generate_series(1,1000000) g),
    c AS (SELECT g, CASE WHEN b<40 THEN 'new' WHEN b<45 THEN 'cancelled' WHEN b<75 THEN 'bronze' WHEN b<92 THEN
    'silver' ELSE 'gold' END cat FROM u) SELECT cat, 100.0*count(*)/1e6, 100*sum(1.0/g)/(SELECT sum(1.0/g) FROM c)
    FROM c GROUP BY cat;`
  - Refuted (10): separate VU pools per scenario; single ramp figures; client vs server spans (to be documented);
    the 1% body check; duration parsing; Prometheus down; pool saturation unobservable (the DB read's timer includes the
    pool wait); "whole request" excludes Tomcat queueing (true, but the client-minus-server gap shows it); native
    memory; stop grace period.
- Error: `run.sh: refusing: containers outside this stack are running ... /infra-postgres-1 /infra-kafka-1 ...` (the
  stack's own containers). `docker compose ps -q` prints 64-character IDs and `docker ps -q` 12-character ones;
  fixed with `--no-trunc` (commit after a1b0627). Then the check run (`MODE=steady RATE=200 WARMUP=10s DURATION=20s
  PREWARM_REQS=5000 infra/load/run.sh check-1`) was VALID end to end. k6's native histograms in Prometheus gave p99
  3.57 ms for it, against 3.55 ms in k6's exact summary.
- First ramp, app on 2 cores (`MODE=ramp STAGES=250:10s,250:30s,...,2500:10s,2500:30s infra/load/run.sh ramp-base-1`,
  commit 8f651a4ad8f8, 2026-11-26, on battery, Low Power Mode off; [data](data/phase-8-ramp-2core-2026-11-26.json)):
  every hold from 250 to 2,500/s was served in full (server 249.9 ... 2,499.6/s), with k6 p99 at 2.05-3.37 ms (native-histogram
  estimates), 0 errors, and the app at 9-26% of its 2 cores. **Wrong assumption:** I expected the 2-core app to saturate
  first. It cost about 0.24 ms of CPU per request against k6's 0.50 ms, so k6 (4 cores at the 60% limit, about 4,800/s)
  would run out first. Also 153 iterations dropped during the climbs (k6 added VUs mid-run: 109 against 100
  pre-allocated). Changes: app on 1 core (`cpuset "0"`, `ActiveProcessorCount=1`), k6 on 5 cores, 200 VUs pre-allocated.
- 2026-11-26, after ramp-base-1: plugged in; `pmset -g custom` now shows `lowpowermode 0` on both battery and AC.
- Ramp on 1 app core (`MODE=ramp STAGES=500:10s,500:30s,...,4000:10s,4000:30s infra/load/run.sh ramp-base-2`)
  failed, and the code was not the cause. Output: `RESULT client latency ms (ramp, exact): ... max=1069557.04` and
  `RESULT server window=1390s` for a 320 s ramp; the 3,000/s hold had server 2,509.9/s, k6 p99 1,812 ms and 16,223
  dropped; 3,500 and 4,000 had no data. `pmset -g log`: `20:36:01 Entering Sleep state due to 'Idle Sleep' ... Using
  AC (Charge:32%) 605 secs`, then `20:54:05 Wake from Deep Idle`; the docker stats file has gaps of 607 s and 473 s
  at the same times. **Wrong assumption:** that AC power prevents sleep (it only stops sleep on battery being urgent;
  idle sleep still happens). The holds before the sleep (500-2,500/s, 20:32:30-20:35:50) are clean: 2,500/s served
  at 48% of the core, k6 p99 3.38 ms. Fixes: run.sh re-executes itself under `caffeinate -is`; a run is INVALID if it
  ran more than 30 s longer than planned, or if docker stats has a gap over 20 s (re-reading ramp-base-2 now prints
  `a 607 s gap between docker stats samples (the machine froze or slept)`).
- Baseline ramp, app on 1 core (`... infra/load/run.sh ramp-base-3`, commit c36c4a4bb385, 2026-11-26 20:57-21:03
  IST, AC power, Low Power Mode off, `caffeinate -is`; [data](data/phase-8-ramp-baseline-2026-11-26.json)). Every
  hold was served in full with 0 errors and 0 dropped. Values per rate: server rps / k6 p99 ms (native-histogram
  estimate) / app CPU share of its core:
  500 → 499.9 / 3.11 / 0.17 · 1,000 → 1,000.3 / 3.20 / 0.22 · 1,500 → 1,500.2 / 3.13 / 0.31 · 2,000 → 1,998.9 /
  **656.82** / 0.53 · 2,500 → 2,501.2 / 5.85 / 0.56 · 3,000 → 2,999.0 / 5.32 / 0.62 · 3,500 → 3,500.4 / 6.54 / 0.74
  · 4,000 → 3,999.2 / 36.99 / 0.81. 1,404 iterations dropped outside the holds. Whole run: app 0.22 ms CPU per
  request, k6 0.55 ms, allocation 667.52 MB/s at 2,204.67 rps mean (about 0.30 MB per request).
- The 2,000/s spike, investigated (Prometheus range queries at 5 s, app logs, Redis):
  - At 21:00:08.06, 52 requests logged `WARN CachingEntitlementReader Cache read failed for user ..., falling back to
    database` with `org.springframework.dao.QueryTimeoutException: Redis command timed out` (the 100 ms command
    timeout), all within 15 ms. In the next scrape: max request 1,384.5 ms, Tomcat threads 51 → 200, JVM threads 105
    → 256, Redis GET max 187.9 ms, DB read max 405.3 ms, Hikari acquire max 346.1 ms, and the GC pause max only 24 ms.
  - Not JIT: `rate(jvm_compilation_time_ms_total)` peaked at start-up (20:57:21), not at 21:00. Not the Prometheus
    scrape: 2,806 samples, 415 KB, median 18.7 ms, p90 26.7 ms (the only scrape over 100 ms was at 20:57:51). Not Redis: `SLOWLOG GET` holds only
    the FLUSHALL (11 ms; threshold 10 ms). So the GETs waited on the CLIENT side: the app's Lettuce I/O thread did not
    run for ≥ 100 ms. The trigger (a JVM pause or the VM's scheduling of the one core) is [UNVERIFIED].
  - The amplifier is clear: one short pause became a 1.4 s stall. Every timed-out read builds an exception, logs a
    WARN with a full stack trace and goes to PostgreSQL, all on the one core. Requests queue, and Tomcat creates 150
    threads.
  - Instrument bug, the Phase 7 lesson again: `entitlement.cache{result="error"}` was created at its first increment,
    so `increase()` reported 0 errors for the window while the counter held 52. All four result series are now
    registered at startup (`CachingEntitlementReaderTest`; this also removes a registry lookup per load).
- Finding the bottleneck with a profile (JFR, `settings=profile`, during a steady 3,000/s run, commit 01bfebb):
  - First recording (`diag-jfr-1`, VALID run, client p99 8.40 ms, app 0.21 ms CPU and 830 MB/s allocated, about
    277 KB per request) was unusable: JFR keeps 64 frames by default and 961 of 1,187 samples were truncated before
    reaching the servlet. (`jfr print` also shows only 5 frames unless given `--stack-depth`.) Re-recorded with
    `-XX:FlightRecorderOptions=stackdepth=512` (`diag-jfr-2`; that run was INVALID, with 1,937 dropped and p99 104 ms,
    because deep-stack sampling costs CPU on one core. It is used for the breakdown only).
  - CPU samples (1,328): request threads 91.6%. **Bean Validation 42.2%**, `EvaluationService.evaluate` 22.4% (of
    which `RulesEngine.evaluate` 13.2%, almost all in its stream `findFirst`/`sorted` per item; the entitlement lookup
    5.6%, with Redis 2.1%, its JSON 1.6% and JDBC 1.4%), Jackson writing the response 9.9%, Jackson reading the request 9.3%,
    http.server.requests observation 3.2%, Tomcat outside the filter chain 4.9%, the Lettuce I/O thread 2.9%, the Prometheus
    scrape 0.2%, logging 0.3%.
  - Inside validation (560 samples): property-path nodes 36.1%, validator engine bookkeeping 32.3%, the regex
    only 10.9%. The cost is Hibernate Validator's per-element cascade over 40 items × about 5 constraints, paid even
    when everything is valid.
  - **Wrong assumption:** the plan's likely candidates (pool size, cache hit rate, per-item lookups) and my own first
    guesses (the Redis round trip, the single Lettuce connection) were not where the time went. The pool was busy
    0.014 connections on average, and Redis was 2.1% of the CPU.
- Fix 1: one container constraint `@ValidItems` (`ItemsValidator`) replaces the per-item annotations plus `@Valid`, with
  the same rules, messages and paths. `ItemsValidatorTest` is a differential test against the old annotations, kept
  unchanged in the test: every edge-case combination, 3,000 generated requests, and `Ids.isValid` (a character loop)
  against the regex on 20,000 strings. On its first run it caught two mistakes of mine:
  - `expected: ["items[0].listPrice | numeric value out of bounds (<7 digits>.<2 digits> expected)"] but was: []`
    for `1.500`. **Wrong assumption:** Hibernate Validator's `@Digits` does NOT strip trailing zeros; 1.500 has 3
    decimals and is rejected.
  - `expected: ["items[1].<list element> | must not be null"]` for a null item: the path is a container-element node,
    not a bean node. Both fixed; 16/16 (with `DiscountControllerTest`).
- First A/B of fix 1 at 3,000/s (`MODE=steady RATE=3000 WARMUP=60s DURATION=120s infra/load/ab.sh fix1 3
  platform1/discount-service:01bfebb9ee89 platform1/discount-service:0ab1556652b6`) produced no usable comparison: 5
  of 6 runs were INVALID (dropped 662 / 37 / 1,741 for A, 846 / 111 for B; only B-r1 was VALID, with client p99
  5.30 ms and app CPU 0.167 ms/request, against 0.21-0.22 for the baseline in the ramp and the JFR run). No WARN logs
  in any run, so Redis timeouts are not needed for a stall. In the worst run (A-r3), the drops coincide with the
  app's core at 94-99% busy: that run cost about 0.27-0.33 ms CPU per request. **Wrong assumption:** that cpuset makes
  the app's core the same from run to run. The Docker VM's CPU 0 is a host thread that macOS can put on a performance
  or an efficiency core (the M4 has both), which cpuset cannot control [UNVERIFIED as the cause; it fits the
  1.5x spread in CPU per request]. 3,000/s on one core is too close to saturation for a comparison, so A/Bs move to
  2,000/s (about 45% of the core).
- Fix 2: `RulesEngine.plan(rules, now)` filters and sorts the active rules once per request; `Plan.evaluate` then
  walks the prepared lists per item (before: one stream with `filter`, `sorted` and `findFirst` per item and per
  rule type, 120 per 40-item request; 13.2% of the CPU in the profile). `RulesEnginePlanTest` is a differential test against
  the old stream code (kept in the test): 2,000 random rule sets (ties, inactive and disabled rules, capped
  percents) × 4 tiers × first-order on/off × 5 products = 80,000 comparisons, all equal. 27 unit + 16 integration
  tests passed.
- Before/after at 2,000/s (`MODE=steady RATE=2000 WARMUP=60s DURATION=120s infra/load/ab.sh cpu 3 <A> <B> <C>`:
  A = baseline 01bfebb, B = fix 1 0ab1556, C = fix 1 + 2 9d0a6f2, interleaved A B C × 3, 2026-11-26 21:47-22:22 IST;
  [data](data/phase-8-fixes-2000rps-2026-11-26.csv), [comparison](data/phase-8-fixes-2000rps-2026-11-26-comparison.txt)).
  All 9 runs VALID. Median [min-max] of 3; "real" = the ranges do not overlap:
  - Fix 1: app CPU 0.211 [0.202-0.214] → 0.160 [0.159-0.161] ms/request (−24.1%, real); allocation 570.3 → 288.2 MB/s
    (−49.5%, real); client p95 1.560 → 1.138 ms (−27.1%, real), p99 4.130 → 3.319 ms (−19.6%, real), p50 within noise;
    server mean 0.291 → 0.223 ms (−23.3%, real).
  - Fix 2: app CPU 0.160 → 0.132 [0.131-0.139] ms/request (−17.9%, real); allocation 288.2 → 144.0 MB/s (−50.0%,
    real); client p95 1.138 → 0.938 ms (−17.6%, real), p99 within noise; server mean 0.223 → 0.194 ms (−13.1%, real).
  - The miss ratio is flagged "+0.2% real" (0.283 vs 0.283): the rule only says the ranges do not overlap, and a
    difference can be "real" and still not matter.
  - Power: the charger was disconnected for part of the session (each result records it): A and B had 2 runs on
    battery and 1 on AC, C had 1 and 2; Low Power Mode was off in all 9. CPU per request is tight within each arm
    whatever the source, and interleaving spreads the conditions over the arms.
- Capacity, before/after (`MODE=ramp STAGES=2000:10s,2000:30s,3000:...,6000:10s,6000:30s MAX_VUS=800 infra/load/ab.sh
  cap 2 <baseline 01bfebb9ee89> <fix 1+2 9d0a6f2e1e25>`, 2026-11-26 22:40-23:05 IST, all on battery, Low Power Mode
  off; [data](data/phase-8-capacity-ramps-2026-11-26.json)). Per hold: k6 p99 (native-histogram estimate), dropped,
  app CPU. SLO = p99 < 50 ms with the hold served in full:
  - Baseline r1: 4,000/s 35.82 ms, 0 dropped, 0.84 → 4,500/s 155.31 ms, 416 dropped → saturated at 99% CPU, at most
    4,598/s served. Highest hold within the SLO: 4,000/s.
  - Baseline r2: missed the SLO already at 2,000/s (p99 109.92 ms) and dropped from 3,000/s; at most 4,819/s served.
  - Fix 1 + 2 r1: within the SLO to 5,000/s (24.34 ms; the 4,500 hold had a transient: 72.41 ms, 184 dropped);
    5,500/s 195.70 ms; 99% CPU at 6,000/s with 5,821/s served.
  - Fix 1 + 2 r2: within the SLO at every hold up to 6,000/s (9.06 ms, 0 dropped, 0.86 of the core). Its real ceiling
    is above 6,000/s, near where k6 reaches its 60% limit (0.57 ms of k6 CPU per request).
  - Reading: maximum served throughput rose from about 4,600-4,800/s to ≥ 5,800-6,000/s (about +25%). The SLO capacity
    is noisy: two runs of the same build differ by a factor of 2 (baseline: 4,000 vs < 2,000/s). The spread comes from
    tail stalls (seconds-long freezes with Tomcat at 200 threads), whose trigger is still [UNVERIFIED]. Those stalls are
    now the main open problem on this path.
- 2026-11-27, stall diagnosis tooling (commit 35f01cd). To tell "the core was not running" from "the stall is inside
  the app": `StallProbe` (a 1 ms sleep loop in its own container pinned to one core, logging every wake-up over 20 ms
  late), one on the app's core 0 and one on core 4, plus the JVM's own safepoint and GC log
  (`-Xlog:safepoint=info,gc=info:file=/tmp/jvm.log:time,uptime`), lined up by `stall_timeline.py`.
  - Error: `(eval):1: command not found: shellcheck`. It is not installed on the host; the earlier check used the
    `koalaman/shellcheck:v0.10.0` image (`docker run --rm -v "$PWD:/mnt:ro" koalaman/shellcheck:v0.10.0 <files>`).
  - Idle probe (15 s, nothing running): the largest lateness was 12 ms on both cores, no gap over 20 ms.
  - Error: the first probe.sh collected the logs in a background subshell; my wait loop then looked for containers
    that subshell had already removed (`error: no such object: stall-probe-0`, repeated). probe.sh now has explicit
    `start` and `collect` steps.
  - **Wrong assumption:** that `http_server_requests_seconds_max` is the slowest request per scrape. Micrometer's max
    decays over about 2 minutes, so one 581 ms request from the warm-up appeared in 19 consecutive scrapes of the
    measured window. The timeline now counts slow requests per scrape from the histogram buckets.
  - Diagnostic run `diag-stall-1` (`ALLOW_FOREIGN=1 BUILD=0 APP_IMAGE=platform1/discount-service:9d0a6f2e1e25
    APP_JAVA_OPTS=<the -Xlog above> MODE=steady RATE=3000 WARMUP=60s DURATION=120s infra/load/run.sh diag-stall-1`,
    2026-11-27 20:01-20:05 IST, AC, Low Power Mode off): VALID and no stall. Client p50 0.18 / p99 5.33 / max 60.10
    ms, 0 dropped, app 0.14 ms CPU per request, 0 requests over 50 ms in the window. Safepoints over 20 ms only in the
    first 18 s after the JVM started (G1 and inline-cache `ICBufferFull`, 21-28 ms). One probe gap on both cores at
    once (20:01:37, 30 and 27 ms) during the pre-warm. When k6 stepped from the pre-warm to 3,000/s (20:02:10), 56
    requests took over 50 ms and Tomcat grew from 34 to 145 threads: the pool balloons on a rate step even without a
    freeze, and the threads stay.
- Candidate fix 3, Tomcat threads capped at 32 (one image, two settings: `ALLOW_FOREIGN=1 APP_JAVA_OPTS=<-Xlog>
  OPTS_B="-Dserver.tomcat.threads.max=32 <-Xlog>" MODE=steady RATE=3000 WARMUP=60s DURATION=120s infra/load/ab.sh
  tthreads 4 <9d0a6f2> <9d0a6f2>`, probes on cores 0 and 4 for all 8 runs, 2026-11-27 20:12-20:43 IST, AC, Low
  Power Mode off). Checked in run B-r1: the JVM flags include the property and `tomcat_threads_config_max_threads` = 32.
  - Result: **no effect, not kept.** 7 of 8 runs VALID. Every client percentile within noise (p99 3.45 [3.38-4.24]
    vs 3.57 [3.51-4.11] ms; p99.9 9.65 vs 9.88 ms; CPU per request 0.143 vs 0.140 ms). Only the thread count changed (max 53-123
    vs 32). The argument for it (fewer runnable threads during a freeze) could not be tested: **no seconds-long
    stall happened in any of the 9 runs today** (yesterday: in most runs at 3,000/s).
  - The one blip (A-r4, INVALID: 65 dropped, client max 137 ms) lines up with a **G1 Remark pause of 87.2 ms**
    (safepoint total 94.3 ms) inside the window, at 213 s uptime, in a cycle started by `CodeCache GC Threshold`: as
    the JIT fills the code cache, G1 runs a cycle that unloads compiled code, and with `ActiveProcessorCount=1`
    the JVM has one GC thread. Every run had one large Remark (9-87 ms; the others 2-8 ms). The server histogram
    shows 0 requests over 50 ms then: requests that arrive during a pause wait in the socket, before Tomcat's
    timer starts, so only the client sees it.
  - The probes saw one **VM-wide freeze**: cores 0 and 4 were both late by 126 and 135 ms within 7 ms of each
    other (20:35:34, during A-r4's pre-warm). Both cores at once is the host not running the VM, not the app.
    Over 45 minutes: core 0 had 2 gaps over 20 ms (38, 126 ms), core 4 had 4 (21, 21, 135, 21 ms).
  - All steady runs so far, by power source (rate 3,000/s; from each result's metadata): on **battery** (2026-11-26,
    fix 1 A/B) 5 of 6 runs dropped iterations (37-1,741) with client max 189-1,312 ms; on **AC** (2026-11-26
    diag-jfr-1 and the 9 runs today) 1 of 10 dropped (65), max 17-137 ms. But the battery runs were also the older
    builds (0.16-0.21 ms CPU per request, about 50-65% of the core at 3,000/s, against 0.14 ms, about 42%). Power
    and headroom are confounded; the next A/B separates them.
- Power vs headroom (`ALLOW_FOREIGN=1 APP_JAVA_OPTS=<-Xlog> MODE=steady RATE=3000 WARMUP=60s DURATION=120s
  infra/load/ab.sh acpow 3 <baseline 01bfebb> <fix 1+2 9d0a6f2>`, probes on, 2026-11-27 20:45-21:09 IST, **all on AC**):
  - Baseline r2 froze on AC: client p99 290.99 ms, p99.9 1,401 ms, max 2,000 ms, 5,966 dropped, server 2,948/s.
    So battery power is not needed for a freeze. Baseline r1 / r3: VALID, p99 6.47 / 7.46 ms. Fix 1+2: 12, 87 and 0
    dropped, max 125 / 135 / 59 ms, never a freeze.
  - During that freeze the probe on core 0 was never more than 31 ms late (core 4: 27 ms). The probe shares core 0
    with the app, so **the core was running**: the freeze is inside the app's container, not the host.
  - **The mechanism (measured):** the app's CPU share (docker stats, 5 s samples) was 67-68% for the first 15 s,
    then 80-98% for the rest of the window, **at the same 3,000/s**. CPU per request rose from 0.23 (r1, r3) to 0.27
    ms. Before it: 3 G1 young pauses of 21.8-23.9 ms within 8 s (20:54:17-25), and probes on both cores 25-31 ms
    late. A small trigger built a backlog; Tomcat went to 200 threads; in that state each request costs more CPU,
    so the headroom that was left (about 30%) could not drain the queue, and the open-model load kept arriving.
    This is a **metastable failure**: the overload keeps itself going after the trigger is gone. The fix build had
    a transient to 64-73% in r2 and fell back to 48-54% (about 50% headroom), and recovered.
  - The thread-cap question is better asked of the build that freezes, and with the same trigger every time:
    `run.sh` gets `FREEZE_MS` (docker pause of the app during the window) and `freeze_recovery.py` (commit 124e49b).
    Smoke run (`FREEZE_MS=1000 FREEZE_AT=25 RATE=1000 ...`): the pause lasted 1,113-1,170 ms (unpause itself
    takes about 0.1 s), the app was running afterwards, and the server histogram counted 4 slow requests while the
    client's max was 1,173 ms (requests that arrive during a freeze are queued before Tomcat's timer starts).
- Failure experiment, an injected 1 s freeze (`OPTS_B=-Dserver.tomcat.threads.max=32
  OPTS_D=-Dserver.tomcat.threads.max=32 FREEZE_MS=1000 FREEZE_AT=90 MODE=steady RATE=3000 WARMUP=60s DURATION=120s
  infra/load/ab.sh frz 3 <baseline> <baseline> <fix 1+2> <fix 1+2>`; A = baseline 200 threads, B = baseline 32,
  C = fix 200, D = fix 32; 2026-11-27 21:12-22:00 IST; reps 1-2 on AC, rep 3 on battery for every arm). Pauses
  lasted 1,091-1,198 ms.
  - **Wrong first reading (mine):** `freeze_recovery.py` defined recovery as "the last scrape with a slow request",
    so one stray slow request near the end read as "not recovered" (B-r2 had 4 slow requests in total). And the
    server's slow count is biased toward 32 threads: with fewer threads the backlog waits in the socket and the
    accept queue, outside Tomcat's timer. Only the client side is a fair comparison here.
  - Client side (k6 native histograms in Prometheus, cumulative counts differenced between pushes; estimates),
    requests over 50 ms. Freeze to +15 s: A 337 / 610 / 869, B 353 / 457 / 2,396, C 303 / 328 / 824, D 304 / 316 /
    382. Rest of the window: A 190 / 545 / 9,396, B 33 / 36 / 2,148, C 260 / 779 / 1,063, D 84 / 132 / 3,022.
  - Reading: **every arm got through the 1 s freeze within about 15 s** (about 300 slow requests is the number of
    k6 connections stuck in the pause), and none stayed degraded because of it. The larger numbers come from
    spontaneous stalls later in the window (A-r3: 371-518 slow per scrape at +25-35 s with the CPU at 100%), which
    the injected freeze did not cause. With 32 threads the medians are lower, but every range overlaps: **within
    noise, and fix 3 is not kept.** It would also break the Phase 7 bulkhead's assumption (50 permits well below the
    thread count).
  - So the natural trigger is not "a 1 s pause". The probe cannot see a core that runs but runs slower (the vCPU on an
    efficiency core), and that would also raise CPU per request at the same load. StallProbe now also measures the
    thread CPU time of a fixed amount of work once a second. Idle test (25 s, cores 0 and 4, nothing running):
    3,130-7,665 µs for the same work, so **the VM's core speed changes by up to 2.4× from second to second**.
- Core speed under load (`infra/load/probe.sh start 1500 0 4`, then 4 × `ALLOW_FOREIGN=1 BUILD=0
  APP_IMAGE=<baseline 01bfebb> MODE=steady RATE=3000 WARMUP=60s DURATION=120s infra/load/run.sh spd-r<i>`, 2026-11-27
  22:02-22:20 IST, battery 72-65%, Low Power Mode off). r1, r2, r4 VALID (p99 5.43-6.08 ms); r3 stalled (341
  dropped, max 367 ms; 169 + 70 slow requests in the scrapes at 22:14:14 and 22:14:19).
  - Under load the core speed was steady: the fixed work took 3,223-3,351 µs on core 0 in every 5 s of r3's window,
    3,339-3,351 µs during the stall (3,660 µs in the scrape after). **A slower core is ruled out for this stall.**
  - What did change: the app's CPU jumped from about 63% to 87.5% for one docker stats sample (22:14:09), at the
    same 3,000/s, just before the slow requests. In Prometheus (10 s windows): GC pause time 68 and 82 ms (others
    46-58 ms), JIT compilation 378 ms in the 10 s ending 22:14:15; but similar JIT bursts (334, 516 ms) at other
    times caused no stall. No WARN logs; Redis command max normal. The baseline allocates about 800-900 MB/s, so it
    runs about 1.7 young GC pauses per second (max 21 ms).
  - **Conclusion, tail stalls.** Trigger [UNVERIFIED], but narrowed by measurement. Ruled out: the host not running
    the core (the probe was on time during freezes), a slower core (stable work time during a stall), the Redis server
    (SLOWLOG clean), single long GC pauses (max 21-24 ms), battery power (a freeze on AC). Seen at stalls:
    short bursts of extra CPU inside the JVM at constant load, with JIT and GC work as candidates; on one core they compete
    with the request threads. What decides the outcome is **headroom**. At 3,000/s on 2026-11-27: the fix 1+2 build
    in 12 runs (diag-stall-1, tthreads ×8, acpow-B ×3) had 0 seconds-long freezes (3 runs dropped 12-87 iterations,
    max ≤ 137 ms); the baseline in 7 runs (acpow-A ×3, spd ×4) had 1 freeze (max 2,000 ms, 5,966 dropped) and 1
    short stall (367 ms, 341 dropped). Fix 1+2 did not remove the trigger; they made the service absorb it.
    No fix 3 is kept. The production answer is headroom (scale out before ~50-60% CPU), more than one core per
    instance (GC and JIT threads would not compete with requests), and load shedding (a concurrency limit that
    rejects fast instead of letting a queue grow); none is built here (see "differs from production").

---

## Glossary

| Term | Meaning |
|---|---|
| A/A test | An experiment whose arms are identical; about α of them should look "significant" by chance, which checks the analysis |
| Advertised listener (Kafka) | The address a broker tells clients to connect to; it must be reachable, never `0.0.0.0` |
| At-least-once delivery | Every message arrives one or more times; duplicates are normal |
| Avalanche (hashing) | A small change in the input changes about half the output bits, so similar IDs land in unrelated buckets |
| BigDecimal | Java's exact decimal type; used for all money here |
| Bucket | A number 0-99 computed from (user, experiment); a variant owns a range of buckets |
| Bulkhead | A limit on how many calls to one dependency can be in flight, so a slow dependency cannot use up every thread (here a semaphore of 50 per instance; over it, an immediate 503) |
| Cache-aside | The app reads the cache, on a miss reads the database, then fills the cache |
| Caffeine | An in-process Java cache library; here used for single-flight loading and the rule cache |
| Canary | Serving a new code path to a small share of real users first (1%, then 5%, ...) and watching errors, latency and mismatches before going further |
| Circuit breaker | Stops calling a dependency for a while after it fails repeatedly, then tries again; not built here (only a bulkhead and timeouts) |
| Connect timeout | How long to wait for a TCP connection to open (200 ms for the order service) |
| Compensation | Undoing a step that already happened (here: `release` a Redis reservation) |
| Conditional update | An `UPDATE ... WHERE <condition>` whose affected-row count tells you if the condition held |
| Confidence interval (95%) | A range built so that 95% of such ranges contain the true difference |
| Correlation ID | An ID attached to one request and printed in every log line it produces |
| Dead-letter topic (DLT) | Where messages go after they fail permanently, with the error in the headers |
| Deadlock | Two transactions each waiting for a lock the other holds; avoided by a consistent lock order |
| Epoch / fencing token | A number that identifies a version of some state; an action carrying an old one is refused |
| Exactly-once effects | The result is as if each message was applied once, even if it was delivered several times |
| Exposure | The record that a user was assigned to a variant (here: one row per user per experiment) |
| Failsafe / Surefire | Maven plugins: Surefire runs unit tests (`*Test`, `*Tests`), Failsafe runs `*IT` integration tests in `verify` |
| Feature flag | A setting read at runtime that switches behaviour without a deploy; here a row in `feature_flags` (`rollout_pct`, `shadow`) |
| Flyway | Runs versioned SQL migration files (`V1__...sql`) in order, once each |
| Graceful shutdown | On stop, finish in-flight requests before exiting |
| HALF_UP | Rounding where .5 goes up (0.025 → 0.03); what customers expect |
| Hash tag (Redis) | `{...}` in a key name; keys with the same tag go to the same cluster slot |
| Hikari | The JDBC connection pool (max 10 connections here) |
| Idempotency key | A client-chosen ID for a request, so retries can be recognised |
| Idempotent | Doing it twice has the same effect as doing it once |
| Intent to treat | Count everyone who was assigned, whatever happened afterwards, so failures cannot change who is in an arm |
| JdbcClient | Spring's fluent API for plain SQL |
| Jitter | Random spread added to a value (here ±20% on TTLs) |
| Kill switch | A flag change that moves all traffic back to the old path at once; here `rollout_pct = 0`, seen by each instance within about the 5 s flag refresh |
| Liveness / readiness probe | Health endpoints: "restart me if this fails" / "don't send me traffic yet" |
| Lost update | Two writers read the same value and the second write overwrites the first |
| Lua script (Redis) | Code that Redis runs atomically, with no other command in between |
| MDC | Per-thread logging context (holds the correlation ID) |
| Micrometer / Prometheus | Metrics library / metrics server that scrapes `/actuator/prometheus` |
| Murmur3 | A fast, non-cryptographic hash with good avalanche; the same in every language that implements it |
| N+1 | Doing one query per item instead of one query for all items |
| Negative caching | Caching "this does not exist" so repeated misses skip the database |
| Offset (Kafka) | A consumer's position in a partition; committing it means "done up to here" |
| p-value | How likely a difference at least this large would be if there were really no difference |
| p50 / p95 / p99 | Latency that 50% / 95% / 99% of requests are faster than |
| Partition (Kafka) | An ordered slice of a topic; messages with the same key go to the same partition |
| Poison pill | A message that can never be processed and blocks its partition if not handled |
| Power | The chance a test detects a real effect of a given size (0.92 here for 10.0% vs 11.5% at 10,000 per arm) |
| Problem details (RFC 7807) | A standard JSON error body: `type`, `title`, `status`, `detail` |
| Ramp | Raising an experiment's traffic in steps (10% → 50% → 100%) |
| Read committed | PostgreSQL's default isolation: each statement sees data committed before it began |
| Read timeout | How long to wait for a response once connected (500 ms for the order service); after it, the call is given up |
| `refreshAfterWrite` | Caffeine: after the interval, serve the old value and reload in the background |
| Row lock | A lock PostgreSQL holds on a row being updated, until the transaction ends |
| Sample-ratio mismatch (SRM) | The observed split between arms differs from the configured one more than chance allows; the result is then not trustworthy |
| SCAN vs KEYS (Redis) | SCAN iterates in small batches; KEYS walks everything at once and blocks Redis |
| Sentinel | A special value meaning "known absent" (here `__absent__`) |
| Shadow traffic | Running the new path on real requests in the background, serving the old answer, and counting where they disagree (`discount_shadow_mismatch_total`) |
| Single-flight | Only one caller loads a missing key; concurrent callers wait for that result |
| Snapshot event | An event carrying the full current state (count + version), not a change |
| Stampede (thundering herd) | Many requests missing one cache key at once and all hitting the database |
| Statement timeout | A limit on how long one SQL statement may run before the driver cancels it |
| Strategy pattern | One interface, one class per variant, chosen at runtime |
| Testcontainers | Starts real Docker containers (PostgreSQL, Redis, Kafka) for tests |
| TTL | Time to live: how long a cache entry is kept |
| Two-proportion z-test | Compares two conversion rates using the normal approximation |
| Unique constraint | A database rule that no two rows share a value; the last line of defence against duplicates |
| Upsert / `ON CONFLICT` | Insert, or update if the key exists, in one statement |
| Variant / arm | One version of the experience in an experiment (control is the unchanged one) |
| Version guard | Apply a change only if its version is newer than the stored one |

---

## Open issues and technical debt

| Issue | Impact | Where |
|---|---|---|
| Redis budget (Option B) can overspend if a reload happens while reservations are in flight | Real, bounded by the in-flight amount; Option B is not the default for this reason | Phase 5 |
| After any Redis restart every campaign must be invalidated (a stale AOF/RDB restore brings back spent budget) | Runbook item, not automated | Phase 5 / Initiative 4 |
| Redis must run with `noeviction` for budget keys | Required but not configured or enforced | Phase 5 / Initiative 4 |
| No reconciliation job (`budget_total − SUM(redemptions)` vs ledger) | Drift would go unnoticed | Phase 5 |
| No campaign admin API, so nothing calls `invalidate()` on pause/edit | Redis mode keeps spending after a pause | Phase 5 |
| Pool size vs row lock not separated in the SQL throughput numbers | The causal claim is unproven ([TBD]) | Phase 5 |
| `processed_events` grows forever (needs retention ≥ topic retention) | Unbounded table | Phase 4 |
| No DLT replay tool | Dead-lettered events need manual handling | Phase 4 |
| Kafka image pinned to 3.8.1 (3.9.0 fails with Testcontainers 1.21.4, cause [UNVERIFIED]) | Revisit when upgrading Testcontainers | Phase 4 |
| Bad rule params fail at evaluation time (a 500 for the users that rule matches; a cold start fails); same-type, same-priority rules tie unpredictably | Should be validated when rules are written | Phases 2-3 |
| Single-flight is per JVM | N instances → N loads for a cold key | Phase 3 |
| No CI, Dockerfile, coverage floor, Prometheus/Grafana in compose; k6 not installed (`brew install k6`); the Python analysis tests are not run by `mvn verify` | Needed by Phase 8 / Initiative 4 | — |
| 16 GB RAM may be tight for the Initiative 2 stack (PostgreSQL, Redis, Kafka, ScyllaDB, Dragonfly, Prometheus, Grafana) | Start only what each phase needs | Initiative 2 |
| Plan failure experiments not done yet: connection churn, memory leak, duplicate discount (drop UNIQUE), alert gap, killed backfill, killed consumer | Scheduled in Initiatives 2 and 4 | — |
| Large campaigns: `load.lua` loads every user key in one call | Needs batching; the size where it becomes a problem is not measured ([TBD]) | Phase 5 |
| Only one RUNNING experiment (V5 index); no layers | Experiments run one after another | Phase 6 |
| No experiment admin API; weights or traffic decreases can be changed by SQL mid-test, which silently reassigns users | Operator discipline only; the analysis cannot detect it | Phase 6 |
| Exposures are not "triggered" (a user is exposed even when the variant cannot change their page) | Dilutes measured effects | Phase 6 |
| No per-variant guardrail metrics (error rate, latency) | A variant-specific failure is visible only through SRM or the simulator | Phase 6 |
| Analysis is fixed-horizon: no sequential testing, no multiple-comparison correction, no revenue metric | Peeking or many arms inflate false positives | Phase 6 |
| pgjdbc `socketTimeout` (30 s) is configured but a silent network partition was not tested | [UNVERIFIED] that it bounds such a hang | Phase 6 |
| No flag admin API: rollout steps and the kill switch are SQL UPDATEs, with no record of who changed what or why (only `updated_at`) | No audit trail; nothing stops a typo like `rollout_pct = 50` instead of `5` | Phase 7 |
| The kill switch needs PostgreSQL and takes up to about 5 s per instance; it is not a hard bound | During a database outage, instances keep the last flags they loaded and cannot be switched | Phase 7 |
| No automatic canary analysis or rollback: a human reads the mismatch, error and latency metrics | A bad step stays live until someone acts | Phase 7 |
| No circuit breaker on the order service (bulkhead and timeouts only) | A dead order service still costs every legacy request up to the 500 ms read timeout | Phase 7 |
| The shadow fills Redis (cache-aside) for legacy-served users | Canary latency on the new path is measured warm, not cold | Phase 7 |
| `cause=unexpected` mixes real bugs with ordinary consumer lag | Needs a version or timestamp comparison to tell them apart | Phase 7 |
