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
                                   entitlement lookup ──┤──► Redis (cache-aside) ──miss──► PostgreSQL (source of truth)
                                                        │
client checkout ──POST /v1/redemptions (Idempotency-Key)┴──► one transaction: INSERT redemption (claims the key),
                                                             then budget ledger: SQL (default) or Redis Lua
Kafka orders.placed ──► idempotent consumer ──► PostgreSQL entitlements ──► evict the Redis key
        ├── retryable failure (e.g. user not known yet) ──► orders.placed.retry ──► ... ──► orders.placed.dlt
        └── invalid payload (poison pill) ──────────────────────────────────────────────► orders.placed.dlt
Prometheus metrics at /actuator/prometheus; health at /actuator/health/{liveness,readiness}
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

Experiments (not part of `mvn verify`; they measure, they do not assert), each run with
`mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=<name>` from `discount-service/`:
`BudgetRaceExperiment`, `BudgetThroughputExperiment`, `BucketingExperiment`, and `ConversionSimulationExperiment`
(add `-Dsim.scenario=aa|ab|ab-broken`; it prints the `python3 analysis/ab_analysis.py ...` command to run next).
Analysis tests: `python3 -m unittest discover -s discount-service/analysis -v`.

**Status** (last verified 2026-11-24 21:36 IST, `mvn -B verify`, Apple M4, 10 cores, 16 GB)
| Initiative / Phase | Status | Tests at the end of the phase (unit / integration) |
|---|---|---|
| I1 P1 Domain model | done | 23 / – |
| I1 P2 Core read API | done | 53 / – |
| I1 P3 Storage and caching | done | 62 / 15 |
| I1 P4 Kafka write path | done | 64 / 21 |
| I1 P5 Budgets and redemption | done | 71 / 60 |
| I1 P6 Experimentation | done | 129 / 75 (+ 18 Python) |
| I1 P7 Rollout · P8 Load testing | not started | – |
| Initiatives 2, 3a, 4 (3b, 3c are stretch, ask first) | not started | – |
The P1-P4 counts come from re-running `mvn -B verify` at each phase's final commit in a clean git worktree (2026-11-23).

**The 11 things to understand**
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
11. Every number in this file was measured on a laptop through Docker Desktop. It shows the mechanism, not production capacity.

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

> WORK IN PROGRESS (started 2026-11-24). Notes are added as things happen; the final section replaces this block.

Planned steps: (1) `feature_flags` table (V6) with a short JVM cache, and a percentage ramp using the Phase 6
bucketing; (2) a simulated slow order service and a legacy client with timeouts; (3) per-request routing between the
legacy and precomputed paths; (4) shadow mode with `discount_shadow_mismatch_total`; (5) a rollout simulation (shadow →
canary steps → kill switch); (6) adversarial review.

Notes so far:
- Step 1 error: `FeatureFlagsTest.aChangeIsSeenAfterTheRefreshInterval:56 » ConcurrentModification`
  (`mvn -B verify -pl discount-service -Dtest='FlagStateTest,FeatureFlagsTest' ... -Dit.test=FeatureFlagsIT`). Running a
  queued Caffeine refresh enqueues follow-up maintenance into the same list; Phase 3's `CachedRuleCatalogTest` already
  drains a copy until the list is empty, and I had not reused that. Fixed the same way; 10/0 + 3/0.
- Steps 2-4 committed (8b78d84 legacy path + simulator, 1b28a4a routing + shadow); targeted tests all passed first time.
  The shadow's log shows the expected reasons, e.g. `Shadow mismatch user=rp-shadow reason=first_order
  served=[first_order=false, tier=BRONZE] shadow=[first_order=true, tier=NONE, version=0]`.
- Step 5 `RolloutRehearsalExperiment` (2026-11-24, Apple M4, 5,000 SYNTHETIC users, simulator 80 ms + 0-40 ms, 16
  client threads; run twice, 198 s each; [data](data/phase-7-rollout-rehearsal-2026-11-24.csv) = run 2):
  - Shadow mismatches equal the generator's prediction at every step, in both runs: 576 / 571 / 545 / 421 / 299 / 0 at
    0 / 1 / 5 / 25 / 50 / 100%. By reason at 0%: first_order 489 (cancelled-only 372 + guest 79 + lagging users at 0
    orders), repeat_tier 87. 0 skipped, 0 errors.
  - Served by precomputed: 47 / 256 / 1,258 / 2,461 / 5,000 of 5,000 at 1 / 5 / 25 / 50 / 100%.
  - Client-side latency, loopback HTTP: legacy p50 104.7-105.5 ms, p99 125.9-126.7 ms; precomputed p50 1.1-2.0 ms,
    p99 4.7-8.9 ms.
  - Order service failing 30% at 25% rollout: legacy 1,169 / 3,742 non-200 (run 1: 1,076), precomputed 0 / 1,258. The
    shadow only compares successful legacy answers, so mismatches were 300 (run 1: 302) instead of the predicted 421.
  - Kill switch by plain UPDATE (no invalidate): legacy served after 4.486 / 3.754 / 3.055 s (run 1: 4.459 / 3.805 /
    3.094), always under the 5 s refresh-after. The delay is 5 s minus the time between the last load and the change.
- Full suite on steps 1-5 (2026-11-25, `mvn -B verify`, Apple M4): 153 unit + 84 integration, 0 failures, 1:22 min;
  Python 18/18.
- Step 6 review (workflow `wf_484d0fa9-856`: 3 reviewers, then one skeptic per finding): 23 findings, 17 confirmed, 6
  refuted. Being fixed now: shadow counted only price differences (a campaign covering the page hid entitlement
  disagreements) and could not tell the expected definitional difference from a bug; mismatch counters were created
  lazily (Prometheus `increase()` misses the first one); comparisons were counted before mismatches (test race); the
  legacy call had no concurrency limit (a slow order service could take every Tomcat thread, including from
  precomputed users); a scheme-less base URL gave a 500, not a 503; no correlation ID or `http.client.requests` on the
  outbound call; flags had no age/value gauge, and a cold failed load retried on every request; `updated_at` never
  changed on UPDATE; the kill-switch "< 5 s" was by construction, not a bound; the shadow warms Redis (not "no side
  effects"); a tautological salt test; the rehearsal's "served" split was a client-side prediction; run-1 figures and
  "198 s" have no saved evidence.
- Fix 1 (dc2983f): mismatch = entitlement disagreement (price only as an invariant), tag `cause=definition|unexpected`
  from the same order history read under ADR 0001, 5 series registered at 0, comparisons counted last.
- Fix 2, bulkhead, failure experiment (2026-11-25, Apple M4; `LegacyBulkheadIT`: Tomcat 8 threads, order service 2 s,
  read timeout 500 ms, 24 concurrent legacy requests, then 8 sequential precomputed ones; command
  `mvn -B verify -pl discount-service -Dtest=NONE -Dit.test=LegacyBulkheadIT [-Dbulkhead.max=1000]
  -Dsurefire.failIfNoSpecifiedTests=false`):
  - Before (no limit, `-Dbulkhead.max=1000`): precomputed `[1429, 3, 2, 2, 2, 2, 2, 2]` ms; legacy all 503 in three
    waves of 8 threads, 549 / 1,064-1,067 / 1,575-1,578 ms (the 500 ms timeout no longer bounds legacy latency); 0
    rejected. Test failed: `LegacyBulkheadIT.aSlowOrderServiceDoesNotStallPrecomputedUsers:116 Expecting actual: ...`
    (the rejected-count assertion, which runs before the latency one).
  - After (bulkhead 4): precomputed `[5, 4, 3, 3, 2, 2, 2, 2]` ms; legacy all 503: 20 rejected in 15-21 ms, 4 cut by
    the read timeout at 523 ms.
- Fix 3 (3c1df3b): flag gauges, one load attempt per interval, V7 `updated_at` trigger, kill-switch wording.
- Rehearsal re-run (with observed split, causes, 5 kill-switch offsets) failed, not because of the code:
  `RolloutRehearsalExperiment.rehearse:90->runPhase:184 » Execution java.net.http.HttpTimeoutException: request
  timed out` and `QueryTimeoutException: Redis command timed out` (`mvn -B verify -pl discount-service
  -Dtest=FlagStateTest -Dit.test=RolloutRehearsalExperiment -Dsurefire.failIfNoSpecifiedTests=false`). The app's
  logs stop at 20:53:24 and resume at 20:58:52; `pmset -g log` shows `Entering Sleep state due to 'Idle Sleep' ...
  Using Batt (Charge:4%)` at 20:53:22 and `Wake from Deep Idle` at 20:58:52. The laptop slept mid-run on battery.
  Re-run on mains power under `caffeinate -i`.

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
| Cache-aside | The app reads the cache, on a miss reads the database, then fills the cache |
| Caffeine | An in-process Java cache library; here used for single-flight loading and the rule cache |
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
| `refreshAfterWrite` | Caffeine: after the interval, serve the old value and reload in the background |
| Row lock | A lock PostgreSQL holds on a row being updated, until the transaction ends |
| Sample-ratio mismatch (SRM) | The observed split between arms differs from the configured one more than chance allows; the result is then not trustworthy |
| SCAN vs KEYS (Redis) | SCAN iterates in small batches; KEYS walks everything at once and blocks Redis |
| Sentinel | A special value meaning "known absent" (here `__absent__`) |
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
