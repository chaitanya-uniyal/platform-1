# ADR 0003: API and operability baseline

Status: accepted (2026-11-23). Plan reference: Initiative 1, Phase 2; production standard in CLAUDE.md.

## Decisions and dependencies added (discount-service)
| Dependency | Why |
|------------|-----|
| `spring-boot-starter-web` | REST endpoint `POST /v1/discounts/evaluate`. |
| `spring-boot-starter-validation` | Bean Validation at the edge: empty list, >50 items, negative or sub-cent prices. |
| `spring-boot-starter-actuator` | Liveness/readiness probes, Micrometer. |
| `micrometer-registry-prometheus` | Prometheus scrape format, the plan's observability stack. |

No new dependency for structured logging (Boot 3.5 ships ECS/JSON), RFC 7807 (Spring's `ProblemDetail`)
or graceful shutdown (`server.shutdown=graceful`).

- **Errors:** one `ApiExceptionHandler` returns `application/problem+json`; validation errors list
  `{field, message}`; unexpected errors return a generic 500 and log the cause (no internals leaked).
- **Correlation ID:** `CorrelationIdFilter` accepts a sane incoming `X-Correlation-Id` or generates one, puts it in
  MDC and echoes it. Unsafe values are replaced (log-injection defence).
- **Logging:** plain pattern by default; `prod` profile switches to JSON (ECS).
- **Clock injected** for testability of rule windows and TTLs.
- **Temporary adapters** (`DefaultRuleCatalog`, `InMemoryEntitlementStore`) sit behind ports (`RuleCatalog`,
  `EntitlementReader`) and are replaced in Phase 3.
