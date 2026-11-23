# Phase checkpoint · Initiative 1 › Phase 2 · Core read API

`Session 1 › Initiative 1 › Phase 2 (of 8)` · steps: [S04](../steps/S04-I1-P2-read-api.md) · prev: [← I1-P1](I1-P1-domain-model.md) · next: [I1-P3 →](I1-P3-storage-and-caching.md)
Design doc: [phase-2-core-read-api.md](../../initiative-1/phase-2-core-read-api.md) · Status: **complete** at `f5b107f`

## Summary
`POST /v1/discounts/evaluate` works end to end against in-memory adapters, with production-grade edges: validation,
problem+json, correlation IDs, probes, metrics and graceful shutdown.

## What was built
A rules engine (strategy per rule type, fixed precedence, priority tie-break, 50% cap), `Pricing` (BigDecimal, HALF_UP
on the discount amount), the API layer, `ApiExceptionHandler`, `CorrelationIdFilter`, config and a prod JSON-logging profile.

## Decisions and alternatives
| Decision | Rejected | ADR |
|---|---|---|
| Strategy pattern + enum precedence, winner takes all | Stacking with a cap; a rules-engine library (Drools) | 0003 / doc |
| Round the discount amount, then subtract | Round the final price (can break list − discount = final) | doc |
| RFC 7807 via Spring `ProblemDetail`, generic 500 | Leaking exception messages to callers | 0003 |
| Sanitised incoming correlation ID | Trusting the header (log injection) | 0003 |

## Errors and fixes
[ERRORS #1-#5](../ERRORS.md): a helper shadowed `post()` (fixed on the 2nd attempt); a wrong test expectation; prometheus
404 in tests (`@AutoConfigureObservability`); `UnsupportedClassVersionError` (use `$JAVA_HOME/bin/java`); a missing scratchpad dir.

## Dead ends
The first sed fix for #1 only matched some lines; the second, anchored pattern fixed it.

## Failure-driven experiments
None planned for this phase.

## Measurements
No latency numbers ([TBD], Phase 8). A functional check at the time (curl): 19.99 at 20% → 15.99; campaign SKU → 70.00; −5 → 400.

## Test state (full module suite at phase end)
Re-run 2026-11-23 ~23:15 IST at `f5b107f`, `mvn -B verify`, Apple Silicon arm64, 16 GB RAM, macOS 27.0.1, Docker Desktop (8 GB), JDK 21.0.8: **Tests run: 53, Failures: 0, Errors: 0**, BUILD SUCCESS.

## Where it differs from production
Rules and entitlements were in-memory and synthetic at this point. No auth. No real catalog traffic.

## Interview questions this phase answers
Why the strategy pattern and fixed precedence? · Why BigDecimal, and where do you round? · What does the cap protect
against? · Why problem+json and hidden internals? · Why validate list size and precision at the edge?

## Revisit
Same-type, same-priority rules tie nondeterministically. Bad rule params fail at evaluation time (validate on write).
