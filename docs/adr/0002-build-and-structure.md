# ADR 0002: Build tool, framework version and package structure

Status: accepted (2026-11-23).

- **Maven multi-module.** Already installed, ubiquitous in Spring shops, explicit XML. A parent POM pins
  Java 21 and inherits the Spring Boot BOM so all dependency versions are a tested, compatible set.
  Rejected: Gradle (faster, but an extra DSL; no problem here that it solves).
- **Spring Boot 3.5.16** (not 4.x): mature line, widest documentation and library compatibility
  (Testcontainers, Resilience4j, Spring Kafka). Revisit when the labs finish.
- **Package-by-feature** under `com.platform1.discount` (`entitlement`, later `rules`, `cache`,
  `consumer`, `budget`, `experiment`). Each plan phase maps to a package; business logic stays out of
  controllers.
- **Modules are added when their initiative starts**; no shared "common" module until two modules need
  the same code.
- **Java 21 pinned** via `java.version`; JDK 21 is selected per shell with `JAVA_HOME`.
