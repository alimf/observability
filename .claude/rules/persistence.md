---
paths:
  - "**/db/migration/**"
  - "**/domain/**"
  - "**/*Repository.java"
  - "deploy/postgres/**"
---

# Persistence and migrations

- Each service owns its schema (`user_schema` in `user_db`, `order_schema` in `order_db`). No cross-service joins,
  foreign keys or shared tables. Another service's data is reached through its API.
- Schema changes go only through Flyway: a new file `V1.<NNN>__<snake_case_description>.sql` with the next number.
  **Never edit a migration that has been committed.** Hibernate is `ddl-auto: validate`, so every entity change
  needs a matching migration in the same change.
- Migrations must work on PostgreSQL and on H2 in PostgreSQL mode (tests). Avoid Postgres-only syntax unless it is
  guarded, and leave column names like `timestamp` unquoted (see the order-service `V1.002` note).
- Name constraints explicitly: `pk_<table>`, `fk_<table>_<col>`, `uq_<table>_<col>`, `chk_<table>_<rule>`,
  `idx_<table>_<col>`. Declare indexes in both the migration and `@Table(indexes=..)`.
- Column types: `UUID` ids, `TIMESTAMP WITH TIME ZONE` ↔ `Instant`, `NUMERIC(19,4)` ↔ `BigDecimal` for money,
  enums as `VARCHAR(30)` + `@Enumerated(STRING)` (never ordinal).
- Entities: `@Version` for optimistic locking, `created_at`/`updated_at` set in `@PrePersist`/`@PreUpdate`, and
  invariants enforced in the entity's methods.
- Breaking changes (rename/drop a column) use expand → migrate → contract over separate migrations, so a running
  older instance keeps working.
- Transactions: the service class is `@Transactional(readOnly = true)` and write methods are `@Transactional`.
  `@Transactional` on a method called from the same class has no effect (no proxy). Don't rely on it (see the
  transaction caveat in `services/order-service/AGENTS.md`).
- Repositories are Spring Data interfaces in the `service` package. Prefer derived queries; use `@Query` only when
  needed. Never expose repositories over REST (no Spring Data REST).
- `deploy/postgres/init-databases.sql` must stay idempotent.
