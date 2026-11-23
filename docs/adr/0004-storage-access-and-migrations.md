# ADR 0004: Storage access (JdbcClient), Flyway migrations, Testcontainers

Status: accepted (2026-11-23). Plan reference: Initiative 1, Phase 3.

- **JdbcClient + SQL, not JPA/Hibernate.** Every access is get/upsert by key or a conditional update
  (`WHERE version < :v`, `WHERE budget_remaining >= :amt`). Those atomic statements are the heart of Phases 4-5 and
  must be visible, not generated. Initiative 2 also moves this data to ScyllaDB, so the entity-graph features of an
  ORM would be unused. Rejected: JPA (hides the SQL we need to reason about; dirty-checking read-modify-write is the
  wrong shape for atomic guards).
- **Flyway, versioned, no auto-DDL.** Schema changes are reviewed code, repeatable on every environment. Needs
  `flyway-core` and `flyway-database-postgresql` (split out since Flyway 10).
- **Constraints in the schema** (CHECK on budget, UNIQUE idempotency key, version >= 0) are the second line of
  defence behind application logic; `SchemaConstraintsIT` proves they fire.
- **Seed rules in a migration (V2) are SYNTHETIC** lab defaults; in production, rules are managed data, not migrations.
- **Credentials from environment**, no defaults in `application.yml`; `local` profile has dev-only credentials.
- **Testcontainers (real PostgreSQL), not H2.** H2 differs in JSONB, `ON CONFLICT ... WHERE`, and locking semantics:
  exactly the behaviours under test. One shared container per suite via `@ServiceConnection`.
- **Surefire + Failsafe split**: `*Test` = fast unit tests; `*IT` = Docker-backed, run in `verify`.
