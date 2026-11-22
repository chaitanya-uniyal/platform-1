

Promotions Platform is one repository with four initiatives built in order: the discount service, the datastore and cache migration, the data pipelines, and the reliability lab. Each later initiative runs on top of the one before, so you learn one domain deeply instead of six shallowly.

| # | Project | Mirrors | One-line pitch | Stack |
|---|---------|---------|----------------|-------|
| 1 | Promotions Platform | Meesho resume | A discount service that grows from a naive read path into a migrated, pipelined, hardened production system | Java 21, Spring Boot, PostgreSQL, Redis, Kafka, ScyllaDB, Dragonfly, Prometheus, Grafana, k6 |
| 2 | Enterprise Integration Platform | Alchelyst resume | A JSON-driven diagnostics engine plus a reconciliation platform with OCR ingestion | Java 21, Spring Boot, Spring Batch, Resilience4j, PostgreSQL, WireMock, PDFBox, Tess4J |
| 3 | RAG Enterprise Knowledge Assistant (personal project) | Your current resume | Document ingestion and grounded question answering over pgvector | Java 21, Spring Boot, Spring AI, PostgreSQL, pgvector |


## Rules that apply to all three

- They sit under Projects on the resume. Your TCS work stays under Experience.
- Every claim in a bullet must be something you ran and can show: a dashboard, a test, a log or a script.
- Numbers come only from your own benchmarks, written with the hardware they were measured on.
- A technology goes into your Skills section only after a module in these repos uses it.

## How each initiative is written up

Every initiative below follows the same order, so you can study it the way you would study a real system:

1. Problem statement: what the business needs.
2. How the problem shows up: the symptoms a real team would notice first.
3. How the team understands it: the investigation that turns symptoms into a diagnosis.
4. How they reach the solution: the design decision and the alternatives rejected.
5. How it is executed in production: design review, flags, shadow traffic, canaries, rollback.
6. What you build: numbered phases, in detail.
7. What you can defend: the interview questions this work answers.
8. Where it differs from production: the honest gap, so you can name it before an interviewer does.

<!-- Page 2 of 39 -->

## Platform 1: Promotions Platform

This platform simulates how a marketplace discount service evolves over its life: first the read path, then a zero-downtime store migration, then a pipeline that must scale twentyfold, then the failures a sale day produces. It mirrors the Meesho resume.

### Repository layout

| Module | What it is | Initiative |
|--------|------------|------------|
| discount-service | Evaluate API, rules engine, Redis cache-aside, Kafka consumers, budgets, A/B bucketing | 1 |
| migration-toolkit | Backfill job, dual-write repository, parity checker, read-cutover controller | 2 |
| refresh-pipeline | Sharded, leased, checkpointed entitlement recompute | 3a |
| scoring-pipeline (stretch) | Feature queries, Python gRPC model server, Java batch client | 3b |
| lake-ingest (stretch) | Kafka to Delta micro-batch writer with a lag dashboard | 3c |
| reliability-lab | Fault switchboard, scenario scripts, postmortems, fraud simulator, runbook | 4 |
| infra/ | Docker Compose, Prometheus, Grafana, Alertmanager, k6 scripts, GitHub Actions | all |

<!-- Page 3 of 39 -->

**Reads hit the cache first; orders update entitlements through Kafka**

```
Catalog service                 discount-service                       Redis, then Dragonfly
on every page view   ───────►   evaluate API, rules engine     ───────► cache-aside, jittered TTL
                                hash-based A/B bucketing
                                        │
                                  rules, budgets                              │ on a miss
                                        ▼                                     │
                                Entitlement store  ◄──────────────────────────┘
                                PostgreSQL, then ScyllaDB
                                        ▲                        ▲
                                updates entitlement              │
                                        │                        │
Kafka: orders.placed  ───────►  Idempotent consumer              refresh-pipeline
retry and dead-letter topics    unique event ID guard            sharded, leased, resumable

Prometheus and Grafana watch latency, cache hit rate, consumer lag and parity mismatches
```

Promotions Platform runtime · 7 components, 7 flows

Page-view reads hit the cache first and fall back to the entitlement store; order events and the refresh pipeline are what update it.

### Initiative 1: Discount Service

#### Problem statement

An e-commerce marketplace shows a price on every product card in search, category and product pages. First-time buyers get a special discount, and repeat buyers get different treatment. The service must answer one question at very high volume: "what discount does this user get on these 40 products?" It has a latency budget of tens of milliseconds, because it sits on the critical path of every page view.

#### How the problem shows up in production

The first version is naive. The catalog service calls the discount service, which calls the order service ("has this user ordered before?"), which queries the orders database. This works at low traffic.

Then the user base grows and a sale event arrives. Distributed traces show the discount lookup is the slowest hop on the search page. The order service's database CPU spikes on every page load, because a transactional system built for checkout is now absorbing browse traffic. Product managers also want to test different discount levels, which forces hardcoded rules to become configurable.

<!-- Page 4 of 39 -->

#### How the team understands it

- **Traces first.** They pull distributed traces for slow search requests and read the time breakdown hop by hop.
- **Access pattern.** They measure the read-to-write ratio. Reads happen on every page view; writes happen only when an order is placed. That asymmetry is the key fact.
- **Call chain.** They list every dependency on the read path and find one that was never designed for this load.
- **Definitions with product.** They ask what "first order" means: first ever, first on the app, or first after a cancelled order? Do refunded orders count? What about guest checkout? An ambiguous definition causes bugs months later, so the answer goes in the design doc.

#### How they reach the solution

Separate the read path from the write path. A user's discount entitlement changes rarely, so it is precomputed and cached. Eligibility becomes a fast key lookup, and the rules become data. When an order event arrives, an asynchronous consumer updates the entitlement.

Alternatives the team rejects, which you should be able to name:

- **Cache the order-service call.** Invalidation would depend on a system that does not publish changes.
- **Add a read replica to the orders database.** This moves the load without removing the coupling.
- **Compute discounts only at checkout.** Product cards must show the discounted price before checkout, so this fails the requirement.

#### How it is executed in production

1. **Design doc.** An HLD (components, data flow) and an LLD (classes, schema, API contracts), reviewed by the team before code is written.
2. **Feature flag.** The new path ships dark behind a flag.
3. **Shadow traffic.** Old and new paths both compute the answer; a comparator logs every mismatch while users see the old answer.
4. **Canary.** Traffic moves to the new path in steps (1%, 5%, 25%, 50%, 100%) while the team watches latency, error rate and mismatch rate at each step.
5. **Rollback.** Always a config flip, never a redeploy.
6. **Handover.** A runbook, dashboards and alerts are in place before the on-call rotation takes ownership.

<!-- Page 5 of 39 -->

#### What you build, in phases

**Phase 1: Domain model and data design.** Define the entities and write the "first order" semantics into a short design document, with your decision on each ambiguous case.

**Phase 2: The core read API.** Build `POST /v1/discounts/evaluate`.

Request: a user ID and a list of items, each with a product ID and list price.

| Table | Key columns | Purpose |
|-------|-------------|---------|
| `entitlements` | `user_id` (PK), `first_order_eligible`, `repeat_tier`, `version`, `updated_at` | The precomputed answer to "what is this user entitled to?" |
| `discount_rules` | `rule_id`, `type`, `params` (JSONB), `priority`, `active_from`, `active_to`, `enabled` | Rules as data, so product can change them without a deploy |
| `campaigns` | `campaign_id`, `budget_total`, `budget_remaining`, `per_user_cap`, `status` | Spend limits |
| `redemptions` | `redemption_id`, `idempotency_key` (unique), `user_id`, `campaign_id`, `amount`, `created_at` | A durable record of every discount spent |
| `processed_events` | `event_id` (PK), `processed_at` | The idempotency guard for the Kafka consumer |
| `experiments` | `experiment_id`, `name`, `variants` (JSONB), `traffic_pct`, `status` | A/B test definitions |
| `exposure_log` | `user_id`, `experiment_id`, `variant`, `ts` | Who saw which variant |

<!-- Page 6 of 39 -->

Response: for each item, the list price, discount percentage, final price, the rule that applied and a short reason string, plus the experiment and variant if one applied.

Rule evaluation uses the strategy pattern: each rule type is a class implementing one interface. A fixed precedence decides which rule wins when several apply (campaign override, then first-order, then repeat tier, then none), with a cap so discounts never stack beyond a maximum.

All money uses `BigDecimal` with an explicit rounding mode. Prices never touch `double`.

Validate input hard: reject empty lists, lists over a size limit and negative prices.

**Phase 3: Storage and caching.** PostgreSQL holds the source of truth. Redis sits in front using the cache-aside pattern.

- Read flow: check Redis; on a miss, load from PostgreSQL, write to Redis, return.
- **Negative caching.** Users with no entitlement get a short-lived sentinel value, so they do not hit the database on every request.
- **TTL jitter.** Each key's expiry gets a random spread (for example plus or minus 20%) so keys written together do not all expire together.
- **Single-flight loading.** When many requests miss the same key at once, only one loads it and the rest wait for that result. Implement it in-process with a loading cache (Caffeine), and document what a cross-instance version would need.
- **Small in-memory layer for rules.** Rules are few and hot, so cache them in the JVM and refresh them in the background.
- Fetch all 40 products' pricing context with one batched call, not 40 calls.

**Phase 4: The write path through Kafka.** Consume `orders.placed` events and update entitlements.

- Key events by user ID so one user's events stay ordered within a partition.
- Process in one database transaction: insert the event ID into `processed_events` (a conflict means a duplicate, so skip), update the entitlement, commit. Commit the Kafka offset only after the database commit.
- **Out-of-order events.** Each event carries a sequence or timestamp. Apply it only if it is newer than the stored `version`.
- **Event before user exists.** Park it on a retry topic with a delay instead of dropping it.
- **Failure path.** Failed events go to `orders.placed.retry`, then to a dead-letter topic `orders.placed.dlt` after a bounded number of attempts, with the error recorded.
- After a successful update, invalidate or overwrite the user's cache key.

<!-- Page 7 of 39 -->

**Phase 5: Budgets and redemption.** Campaign budgets and per-user caps must be enforced atomically.

- **Option A:** a conditional SQL update, `UPDATE campaigns SET budget_remaining = budget_remaining - :amt WHERE campaign_id = :id AND budget_remaining >= :amt`, then check the affected row count.
- **Option B:** a Redis Lua script that checks and decrements in one atomic step.
- Build both and record the throughput and consistency trade-off in your notes.
- **Idempotency keys.** A client retry with the same key returns the original result and never spends twice. The unique constraint on `redemptions.idempotency_key` is the safety net.

**Phase 6: Experimentation.**

- **Deterministic bucketing.** Compute `hash(userId + experimentId) mod 100` with a stable hash such as Murmur3. The same user always gets the same variant, with no stored assignment and no lookup.
- **Exposure logging.** Record one exposure event per user per experiment, deduplicated.
- **Simulator.** Generate synthetic users and orders where each variant has a different underlying conversion rate.
- **Analysis script.** Compare conversion between variants with a two-proportion z-test, and check for sample-ratio mismatch (the observed split should match the configured split).
- Everything this produces is synthetic. What you demonstrate is the mechanism, never a business result.

**Phase 7: Rollout machinery.**

- Feature flags in a config table, read with a short cache.
- A percentage ramp using the same hash-based bucketing as experiments.
- A "legacy" implementation that calls a deliberately slow simulated order service.
- A shadow mode that runs both paths, serves the legacy answer and emits `discount_shadow_mismatch_total` when they disagree.

**Phase 8: Load testing and tuning.**

- Write k6 scripts with realistic requests: 40 products per call, user IDs drawn from a skewed (Zipf-like) distribution so some users are hot.
- Record p50, p95, p99, throughput and error rate, with your hardware noted.
- Find the bottleneck with metrics, then fix it. Likely candidates are connection pool size, serialization cost, cache hit rate and per-item lookups.
- Keep a before-and-after table for each change.

<!-- Page 8 of 39 -->

#### What you can defend

- Why precompute and cache instead of calling the order service?
- What happens on a cache stampede, and how did you prevent it?
- How do two concurrent requests avoid spending the last unit of budget?
- Why is hash-based bucketing better than storing a random assignment?
- What happens if a Kafka event is processed twice, or arrives before the user exists?
- Why commit the offset after the database commit, and what does that cost you?

#### Where it differs from production

One machine, synthetic data, no real traffic shape, no stakeholders and no on-call. Say so first, then give the production version from the sections above.

### Initiative 2: Zero-Downtime Datastore and Cache Migration

#### Problem statement

The entitlement data (user to discount state) has outgrown its original store. In the simulation it is a relational table with write pressure on hot partitions, rising storage cost and a read latency that no longer fits the budget. Move it to a store built for this access pattern, ScyllaDB (Cassandra-compatible, runs in Docker), with zero downtime and no data loss. Separately, replace Redis with Dragonfly (Redis-protocol compatible, multithreaded, more memory-efficient) without a cold-cache outage.

#### How the problem shows up in production

- A cost review flags the datastore as one of the largest line items.
- Latency dashboards show read p99 creeping up month over month.
- A capacity forecast shows the current store will not cope with next year's growth.
- Operationally, the managed service or vendor may also be a constraint: limited tuning, slow support, or pricing that scales badly with data size.

<!-- Page 9 of 39 -->

#### How the team understands it

They characterize the workload before choosing anything: read-to-write ratio, key distribution, value size and query shapes. Here every query is "get by user ID" or "upsert by user ID". That means the relational features (joins, ad hoc queries, multi-row transactions) go unused, and a key-value or wide-column store fits.

Then they run a proof-of-concept benchmark with production-shaped data, comparing two or three candidates on latency, throughput, cost and operational burden. The results go into a decision document that names the winner and the reasons the others lost.

#### How they reach the solution

An online migration using the expand-and-contract pattern, never a big-bang cutover. Every stage is reversible, and no stage is entered until the previous one is verified. A big-bang cutover is rejected because a single mistake means downtime or lost data, with no way back.

#### How it is executed in production

1. **Model for the new store.** Cassandra-style modelling is query-first. Choose the partition key from the access pattern and avoid unbounded partitions.
2. **Backfill.** Bulk-copy historical data with checkpointing, a rate limit so the source is not hurt, and the ability to resume after a failure.
3. **Dual writes.** Every write goes to both stores. The old store is still the source of truth.
4. **Parity checking.** An asynchronous verifier samples keys, compares both stores and emits mismatch metrics. It runs continuously, not once. Mismatches are investigated until the rate stays at zero for a sustained period.
5. **Shadow reads.** Read from both stores, serve the old one, and compare in the background.
6. **Staged read cutover.** Serve reads from the new store for 1%, 10%, 50%, then 100% of traffic, with rollback available at every step.
7. **Flip the source of truth.** Writes now go to the new store first. Reverse dual-writing continues for a safety window.
8. **Decommission.** Stop writes to the old store, keep a snapshot for a defined period, then delete.

For the cache swap, the new node is configured as a replica of the live cache, so it warms with real keys instead of starting cold. The team verifies key counts and memory, then moves clients over in stages by instance or by configuration, keeping the old tier as a fallback until the new one has carried a full traffic cycle.

<!-- Page 10 of 39 -->

#### What you build, in phases

**Phase 1: Seed realistic data.** Generate several million entitlement rows in PostgreSQL. Make the user distribution skewed, so a minority of users generate most reads and writes. This is what exposes hot-key behaviour later.

**Phase 2: Schema design on ScyllaDB.**

- Write the query-first design: one table keyed by `user_id`, holding the entitlement fields and a version.
- Document the consistency-level choice. `LOCAL_QUORUM` gives stronger guarantees at higher latency; `ONE` is faster but can return stale data. State which you chose for reads and for writes, and why.
- Document how TTLs and deletes behave in Cassandra-style stores (tombstones), and decide what the migration does about them.

**Phase 3: Migration tool (backfill).**

- Read the source in key-ordered pages, never with an unbounded `SELECT *`.
- Write a checkpoint after each page: the last key copied and a count.
- Apply a rate limiter so the source database is not overloaded.
- Make writes idempotent (upserts by key and version), so replaying a page is harmless.
- Test by killing the job mid-run and confirming it resumes from its checkpoint with no duplicates and no gaps.

**Phase 4: Dual-write layer.**

- Build a repository abstraction with pluggable write strategies: old only, dual (old is primary), dual (new is primary), new only.
- **Partial failure.** The hard case is a write that succeeds on one store and fails on the other. Handle it with a retry queue or a transactional outbox, plus a reconciliation sweep that repairs any divergence it finds.
- The strategy is switched by configuration, with no redeploy.

**Phase 5: Parity checker.**

- **Sampling mode.** Compare a random sample of keys continuously and expose a mismatch rate to Prometheus.
- **Full-scan mode.** Compare every key, run before each cutover step.
- Classify mismatches: missing in new, stale in new, different value. Each class has a different likely cause.

<!-- Page 11 of 39 -->

**Phase 6: Read cutover controller.**

- Route a configurable percentage of reads to the new store, chosen by hashing the user ID so a given user always takes the same path.
- A shadow-read mode compares both answers and logs differences without affecting the response.
- Rollback is setting the percentage back to zero.

**Phase 7: Cache replacement (Redis to Dragonfly).**

- Run Dragonfly as a replica of the live Redis instance and confirm key counts match.
- Run the same k6 load test against both and compare memory per million keys and latency percentiles.
- Switch client configuration in stages and test the rollback.
- Review the behavioural differences that could break you: supported commands, Lua script behaviour, eviction policy, persistence and replication semantics.

**Phase 8: Failure drills.**

- Kill the new store partway through the backfill and confirm the checkpoint resumes correctly.
- Inject write failures into the dual-write path and confirm the parity dashboard shows them.
- Corrupt a handful of rows in the new store and confirm the parity checker finds exactly those rows.
- Practise the rollback at every cutover percentage.

#### What you can defend

- Why not a big-bang migration?
- What happens if a dual write half-succeeds, and how is it repaired?
- How do you know the data matches, and what could your checker have missed?
- How did you choose the partition key, and what is a hot partition?
- How are deletes and TTLs handled across the two stores?
- Which semantic differences between Redis and Dragonfly could break an application?

<!-- Page 12 of 39 -->

#### Where it differs from production

Your dataset is millions of rows, not billions. You have no real hot-partition traffic, no multi-datacenter replication and no data-governance review. Your parity checker is the same idea as production's but runs against a table you generated yourself, so say what you did to make the test adversarial (injected corruption, killed jobs).

### Initiative 3: Data Pipelines

Three pipelines make up this initiative. 3a is core and must be finished. 3b and 3c are stretch modules that you build only if the core is solid.

#### 3a: Discount Refresh Pipeline (core)

**Problem statement.** Every cycle, entitlements are recomputed for every user. The job was designed for 5 million users, but the user base is heading toward 100 million. It runs too long, cannot be restarted midway and hammers the datastore while it runs.

**How the problem shows up.** The job's runtime trend on a dashboard creeps toward the length of the cycle itself, so one run barely finishes before the next starts. Then a run fails at 80% and has to restart from zero. That failure exposes the real design flaw: there is no checkpointing.

**How the team understands it.** They write a capacity plan. Per-user processing cost multiplied by user count gives the total work. Total work divided by worker throughput gives the duration. Then they notice the datastore's write capacity is the real ceiling, not the workers: adding workers makes the job fail faster, not finish sooner.

**How they reach the solution.**

- Shard users into key ranges and process each shard independently.
- Checkpoint each shard, so a failure loses minutes, not hours.
- Make writes idempotent using a cycle version, so replaying a shard gives the same result.
- Rate-limit writes to protect the store.
- Ship it with a dry-run mode and a runbook.

**How it is executed in production.** The new pipeline first runs in dry-run mode, computing results without writing them, and its output is compared with the old job's. Then it runs for real on a small slice of users, then on all of them. The old job stays available for a few cycles as a fallback.

<!-- Page 13 of 39 -->

**What you build.**

1. **Synthetic user table.** Generate a large user table with a spread of order histories.
2. **Shard planner.** Split users by ID range into shards of roughly equal work. Equal row counts are not enough if some users take far longer to process, so size by measured cost.
3. **Worker pool with leases.** Workers claim shards by taking a time-limited lease in the database. If a worker dies, its lease expires and another worker takes the shard.
4. **Checkpoint table.** Record each shard's state (pending, running, done, failed), the last processed key and a heartbeat timestamp.
5. **Idempotent writes.** Stamp every write with a `cycle_id`. Replaying a shard overwrites its own earlier output and never duplicates it.
6. **Backpressure and rate limiting.** A token-bucket limiter caps writes per second. Workers slow down when the store's latency rises.
7. **Failure testing.** Kill workers mid-run, expire a lease on purpose and run two workers against one shard. Verify the final output has no duplicates and no gaps.
8. **Capacity model.** Measure throughput at your real scale, then extrapolate to 100 million users. Label the result clearly as an extrapolation, and state which bottleneck you expect to appear first.

**What you can defend.** How leases prevent two workers processing one shard. What happens if a worker is slow but not dead. Why idempotent writes matter more than exactly-once processing. How you chose shard size.

#### 3b: Repeat-Buyer Scoring Pipeline (stretch)

**Problem statement.** Repeat buyers should not all get one flat discount. A model scores each user's likelihood to reorder, and the score decides the discount tier. The pipeline runs in batch, and its effect is evaluated through the A/B framework from Initiative 1.

**The production story.** Data science owns the model. Engineering owns the plumbing: computing features from order history (recency, frequency, average order value) with SQL on a lake query engine, calling model serving over gRPC in batches, and handling slow or failing inference with timeouts and a default-discount fallback. The team also learns two habits the hard way: version everything (the model version travels with each score) and log scores for later audit.

**What you build.**

- Order history stored as Parquet, with feature queries run on Trino, or on DuckDB if Trino is too heavy for your machine.
- A small Python gRPC model server with two or three scikit-learn models trained on synthetic data. The quality of the model is not the point.
- A Java batch client that sends users in batches, sets a deadline on every call, retries safely and falls back to the default tier when inference fails.
- Kafka publication of scores, with a consumer that loads them into the serving store.
- Wiring into the experiment framework, so a tier assignment is just another variant.

**What you can defend.** Why batch scoring instead of scoring on every request. What happens when the model server is slow. How you version models and roll one back. How a score ends up in the A/B framework.

<!-- Page 14 of 39 -->

#### 3c: Kafka-to-Lake Ingestion (stretch)

**Problem statement.** A high-volume stream of enrichment events (for example translated product titles) must land in a lake table for analytics and also be queryable from a service.

**The production story.** A consumer's lag grows during traffic peaks. Writing each event separately produces thousands of tiny files in the lake, which makes queries slow. The fix is micro-batching, an idempotent merge keyed by event ID and a lag dashboard with alerts.

**What you build.**

- A Java consumer that groups events into micro-batches by size or time window.
- Writes into a Delta table, using local Spark or delta-rs.
- A merge keyed by event ID, so redelivered events do not create duplicates.
- A Grafana dashboard for consumer lag, throughput and error rate.
- A replay test: stop the consumer, let lag build, restart it, and confirm no events were lost or duplicated.

**What you can defend.** Why micro-batching helps. What the small-files problem is. How the merge makes redelivery harmless. What you alert on, and why lag alone is not enough.

#### Where Initiative 3 differs from production

Your scale is one machine and a few million users. Your capacity numbers are extrapolations, and you must say so every time you quote them.

<!-- Page 15 of 39 -->

### Initiative 4: Reliability, Fraud and Security Hardening

This initiative runs on top of the discount service. You deliberately introduce each failure, observe it through monitoring, diagnose it and fix it. The honest label for it is a fault-injection and hardening lab, and each scenario ends in a before-and-after capture and a short postmortem.

#### The method, applied to every scenario

1. Switch on the fault through a flag in the fault-injection switchboard.
2. Generate load with the k6 script for that scenario.
3. Observe with Prometheus and Grafana, and record what the symptoms look like.
4. Diagnose using the tools a real engineer would use, and write down the evidence.
5. Fix, then repeat the same load and capture the after state.
6. Write the postmortem: timeline, root cause, detection gap, fix, follow-ups.
7. Add a guard: an alert, a test or a detector so the failure cannot silently return.

#### Scenario a: HTTP connection churn

**How it shows up.** A service opens a new connection for every downstream call, or keep-alive is misconfigured. Symptoms are many sockets stuck in `TIME_WAIT`, TLS handshake cost on every request, latency spikes under load, and downstream teams complaining about connection counts.

**How the team diagnoses it.** Connection-count metrics show the climb. `ss` or `netstat` shows the socket states. Reading the HTTP client configuration confirms there is no pooling or keep-alive.

**The fix.** A single shared, pooled HTTP client with keep-alive, pool limits and sensible connect, read and total timeouts.

**In your lab.** The switchboard makes the discount service build a fresh client per call to the simulated order service. Capture connection counts and p99 before and after.

#### Scenario b: Out-of-memory kills

**How it shows up.** Memory climbs until the container is killed. Symptoms are restarts and a sawtooth memory graph.

**How the team diagnoses it.** GC logs show the heap never recovering. A heap dump opened in a memory analyzer shows what holds the memory: an unbounded in-memory map, a response buffered whole, or a thread-local never cleared. A container limit that the JVM ignores can cause the same symptom with no leak at all, so check JVM flags too.

<!-- Page 16 of 39 -->

**The fix.** Bounded caches with eviction, streaming instead of buffering, and JVM settings that respect the container's memory limit. Confirm with a soak test that runs long enough to show a flat line.

**In your lab.** The switchboard enables an unbounded per-user map. Run a soak test, take a heap dump, find the retaining path, fix it and run the soak again.

#### Scenario c: Duplicate discount

**How it shows up.** Two paths apply the same discount: a client retry plus a Kafka redelivery. Customers complain, or a reconciliation job catches it.

**The fix.** An idempotency key with a unique constraint, then a detector query and an alert, so a recurrence is caught in minutes and not by a customer.

**In your lab.** Send the same redemption twice, concurrently and sequentially, and redeliver the same event. Show the duplicates, then show the constraint rejecting them and the detector reporting zero.

#### Scenario d: The detection gap

**How it shows up.** An outage goes unnoticed for an hour because the alerts watch only HTTP 5xx, while the failure returned 200 with empty discounts.

**The fix.** Business-level alerting: an alert when the ratio of requests that received a discount drops below its normal band, plus SLO burn-rate alerts. A rule worth remembering: every incident should end with a monitoring improvement.

**In your lab.** The switchboard makes the rules engine silently return no discounts. Show that the 5xx alert stays quiet, then add the business alert and show it firing.

#### Scenario e: Fraud pattern

**How it shows up.** A bot farm creates many accounts to claim the first-order discount repeatedly. The first sign is a budget burning faster than forecast.

**How the team detects it.** Clustering on shared attributes (device, address, phone number), bursts of signups, and request velocity per device.

**The response.** Rules for velocity limits and shared-attribute flags, a review queue, blocklists, and coordination with trust and safety and data science teams.

<!-- Page 17 of 39 -->

**In your lab.** Build a fraud simulator that generates normal traffic with injected bot clusters. Write the detection rules, then measure precision and recall against the clusters you injected.

#### Scenario f: Security findings and credential rotation

**How it shows up.** Scanners flag a vulnerable dependency and a credential that needs rotating.

**The fix.** Upgrade the dependency and run the tests. For zero-downtime rotation, the service accepts both old and new credentials during an overlap window, clients move to the new one, then the old one is retired.

**In your lab.** Implement dual-credential acceptance, run a live request stream and rotate mid-stream. The success criterion is zero failed requests.

#### Scenario g: Test debt

**How it shows up.** Low coverage means nobody is confident refactoring. The team adds unit tests (JUnit, Mockito), integration tests (Testcontainers against real PostgreSQL, Redis and Kafka) and measures coverage with JaCoCo. Mutation testing with PIT then checks whether the tests would actually catch a bug.

**In your lab.** Record your baseline coverage and mutation score early, improve both, and enforce a floor in CI.

#### What you build

1. **Observability stack.** Prometheus metrics (latency histograms, cache hit rate, consumer lag, connection-pool usage, discount-applied ratio), Grafana dashboards and Alertmanager rules.
2. **Fault-injection switchboard.** One flag per scenario above, controlled at runtime.
3. **A scenario script per fault.** It triggers the fault, captures the dashboards, and records the diagnosis and the fix with before and after.
4. **A blameless postmortem per scenario.** Timeline, root cause, detection gap, fix and follow-ups, written as short lab reports.
5. **Fraud simulator and detection rules,** with a simple report of what was caught and missed.
6. **Dual-credential rotation,** tested with a live request stream.
7. **CI pipeline in GitHub Actions.** Build, tests, JaCoCo coverage floor, PIT mutation testing and a dependency vulnerability scan.

<!-- Page 18 of 39 -->

8. **Sale-day runbook.** What to watch, thresholds, who to escalate to, and how to roll back.

#### What you can defend

- How do you tell a memory leak from legitimate growth?
- Why can a healthy 200 response hide an outage, and what is an SLO?
- What does an idempotency key protect against that retry logic alone cannot?
- What does mutation testing reveal that coverage does not?
- How would you rotate a credential with no downtime?

#### Where it differs from production

The faults are ones you injected, so you knew they were there. In production the hard part is the search. Say that plainly, then describe how you would narrow the search from symptoms to cause: metrics first, then logs, then traces, then heap or thread dumps.
