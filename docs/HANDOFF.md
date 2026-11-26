# Handoff

**Status (2026-11-26, after commit 405098c):** Initiative 1, Phases 1-7 done. **Phase 8 "Load testing and tuning" in
progress (approved by the user's "go").** Steps 1-3 done, step 4 has two fixes measured, step 5 (CI) done; remaining:
decide on fix 3 (tail stalls), step 6 adversarial review, full suite, step 7 docs + the Initiative 1 retrospective,
then STOP.

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. Initiative 1 (discount service), then 2, 3a, 4.

**Where things live.** Scope `docs/PLAN.md`; rules `CLAUDE.md`; everything learned in `docs/HANDBOOK.md` (the Phase 8
section is still a `> WORK IN PROGRESS` block with every note, error and measurement, in order: read it first); raw
data `docs/data/phase-8-*` (ramp on 2 cores, baseline ramp, fixes at 2,000/s CSV + comparison, capacity ramps).

**What exists (Phase 8).**
- Instruments (64b4d20, 01bfebb): http.server.requests buckets (50 us floor), Tomcat MBeans, Lettuce buckets,
  `entitlement.lookups`, `entitlement.db.load`, `entitlement.cache` registered eagerly. `LoadMetricsIT`.
- Harness: `discount-service/Dockerfile` (layers, non-root, commit label), `infra/docker-compose.yml` profile `load`
  (cpusets: app 0 = ONE core, postgres 1-2, redis 3, kafka/prometheus/grafana 4, k6 5-9; ports on 127.0.0.1),
  Prometheus 5 s, Grafana dashboard (k6 native histograms, testid filter), `infra/load/{seed.sql, reset.sql, run.sh,
  server_stats.py, ab.sh, aggregate.py, ramp_steps.py}`, `infra/k6/{evaluate.js, lib/zipf.js, zipf-check.js}`.
  run.sh: refuses Low Power Mode / dirty tree / foreign containers, builds HEAD into `platform1/discount-service:<sha>`,
  resets, flushes Redis, fresh JVM, 120,000-request pre-warm, k6, VALID/INVALID verdict, runs under caffeinate -is.
- CI (ac0d133): `.github/workflows/ci.yml` + JaCoCo floor 0.93 lines / 0.78 branches (measured 94.59% / 80.28%). CI
  never ran on GitHub (no remote): [UNVERIFIED].
- Fix 1 (0ab1556): `@ValidItems`/`ItemsValidator` + `Ids.isValid` replace the per-item Bean Validation cascade
  (42.2% of CPU in JFR). Differential `ItemsValidatorTest`.
- Fix 2 (9d0a6f2): `RulesEngine.plan(rules, now)` once per request (13.2% of CPU). Differential `RulesEnginePlanTest`.
- Measured at 2,000/s (all VALID): CPU/request 0.211 -> 0.160 -> 0.132 ms; alloc 570 -> 288 -> 144 MB/s; p95
  1.56 -> 1.14 -> 0.94 ms; p99 4.13 -> 3.32 ms (fix 2: within noise). Capacity: max served about 4,600-4,800/s ->
  >= 5,800-6,000/s; SLO capacity noisy because of tail stalls.

**Open problem: tail stalls.** Seconds-long freezes (server max request 0.6-2.6 s, Tomcat grows to 200 threads) in
most runs at >= 3,000/s on one core; once with a burst of 52 Redis command timeouts (client side: Redis SLOWLOG was
clean). Trigger [UNVERIFIED]: candidates are the VM's core moving between performance and efficiency host cores, or
CPU starvation of the single Lettuce I/O thread among 200 runnable Tomcat threads. A candidate fix 3 is
`server.tomcat.threads.max` sized to the core (for example 32) and rate-limited stack traces on cache-read failures; it must be
A/B measured (ab.sh at 3,000/s, 3+ runs) before it is claimed.

**Next actions, in order:**
1. Fix 3 decision: A/B `server.tomcat.threads.max` 200 vs a small value (build two commits, or add a config env
   override) at 3,000/s; keep it only if the dropped count / p99 improve beyond the ranges. Record either way.
2. Step 6: adversarial review workflow over Phase 8 code and docs (like Phases 6-7); fix confirmed findings.
3. Full `mvn -B verify` + Python tests; record counts and coverage.
4. Step 7: replace the WIP block with the full Phase 8 section (fixed subheadings). Must include: decisions
   (k6 in Docker; open model; cpusets and why the app has 1 core; fixed-count pre-warm; validity rules; interleaved
   A/B + non-overlap rule; JaCoCo as a new build plugin; Zipf s=1.0 and the per-request mix; correlation ID sent;
   prod profile); wrong assumptions (2-core app would saturate first; AC prevents sleep; @Digits strips zeros; the
   plan's candidates were the bottleneck; cpuset = same core speed); errors (all in the WIP block); failure
   experiments; measurements tables (baseline, before/after per fix, capacity); "differs from production" (one
   laptop, one instance, synthetic Zipf users, loopback network in one VM, host P/E cores, k6 cost, no real traffic
   shape, CI never run, no autoscaling); Defend it (plan's six questions). Update Start here (architecture: load
   stack; status table with P7 and P8 test counts; how to run a load test, actually run), Glossary (open/closed model,
   coordinated omission, Zipf, knee, Little's law, JFR, native histogram, A/A test, noise floor), Open issues (tail
   stalls, CI unverified, generator limit near 6,000/s, per-item counter lookups 1.9%). Add the Initiative 1
   retrospective. Commit, overwrite this file, STOP with a 3-5 line report.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B verify
python3 -m unittest discover -s discount-service/analysis -v
docker compose -f infra/docker-compose.yml --profile load up -d --wait postgres redis kafka prometheus grafana
docker compose -f infra/docker-compose.yml exec -T postgres psql -U discount -d discount -v n=1000000 -f - < infra/load/seed.sql
MODE=steady RATE=2000 WARMUP=60s DURATION=120s infra/load/run.sh <name>      # one run
infra/load/ab.sh <name> 3 platform1/discount-service:<sha-A> platform1/discount-service:<sha-B>   # A/B
```
Long runs must be started in the background (the tool timeout is 10 min). Never run Maven while a measurement runs.
