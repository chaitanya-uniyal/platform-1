# S04 · Initiative 1 › Phase 2 · Core read API

`Session 1 › Initiative 1 › Phase 2 › Step S04 (1 of 1 in phase)` · prev: [← S03](S03-I1-P1-domain-model.md) · next: [S05 →](S05-I1-P3-postgres-flyway.md) · phase: [I1-P2](../phases/I1-P2-core-read-api.md)
Written 2026-11-23 as a backfill from git + a real re-run of the tests at this commit.

## What we did
`POST /v1/discounts/evaluate`: a strategy-pattern rules engine (campaign override > first order > repeat tier), a
50% cap, and `BigDecimal` pricing that rounds the discount amount HALF_UP. Validation (1-50 items, prices >= 0 with
at most 2 decimals), RFC 7807 errors, a correlation-ID filter, actuator probes, Prometheus metrics and graceful shutdown.
Rules and entitlements come from temporary in-memory adapters.

## Why
Every product card needs a price within tens of milliseconds, product wants rules as data, and money must be exact.

## Commit
`f5b107f` (2026-11-23 22:37) feat(api): add evaluate endpoint, rules engine, validation, problem details and metrics. 34 files, +971/−1.

## Files changed
`api/*` (controller, request/response, service), `rules/*` (17 classes), `web/*` (exception handler, correlation
filter, clock), `entitlement/{EntitlementReader,InMemoryEntitlementStore}`, `application.yml`, `application-prod.yml`,
`pom.xml` (+web, validation, actuator, prometheus), 3 test classes, ADR 0003, phase-2 doc

## Tests
Re-run 2026-11-23 ~23:16 IST in a temporary git worktree at this commit, `mvn -B verify`, Apple Silicon arm64 16 GB, Docker Desktop, JDK 21.0.8:
`RulesEngineTest` 10, `PricingTest` 8, `DiscountControllerTest` 12 (+ 23 earlier) → **Tests run: 53, Failures: 0, Errors: 0**.
Also, at the time: a real `curl` run (19.99 → 15.99; `promo-sku-1` → 70.00; −5 → 400 problem+json; graceful shutdown in the log).

## Errors hit
[ERRORS #1-#5](../ERRORS.md): helper name shadowed `post()` (two sed attempts); wrong test expectation 0.03 vs 0.02;
prometheus 404 in tests; `UnsupportedClassVersionError` (java 17 on PATH); missing scratchpad dir.

## Decisions
ADR 0003. Winner takes all (no stacking); round the discount amount, not the final price.

## Next
[S05](S05-I1-P3-postgres-flyway.md): PostgreSQL.
