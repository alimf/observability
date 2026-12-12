---
paths:
  - "**/db/migration/**"
  - "**/domain/**"
  - "**/*Repository.java"
  - "**/*Entity.java"
  - "deploy/postgres/**"
---

# Persistence and Migrations

## Data ownership

- Each service owns its database and schema (e.g. `user_schema` in `user_db`, `order_schema` in `order_db`).
- No cross-service joins, foreign keys or shared tables.
- Access another service's data through its API.

## Schema migrations

- Flyway owns schema changes; Hibernate uses `ddl-auto: validate`.
- Naming: `V1.<NNN>__<snake_case_description>.sql` (next sequence).
- NEVER modify a committed migration; add a new one.
- Ship the migration in the same change as the entity edit; `validate` fails startup otherwise.
- Migrations must run on PostgreSQL and H2 (PostgreSQL mode, used in tests).
- Guard PostgreSQL-specific syntax.
- Leave column names unquoted, even reserved-looking ones like `timestamp` (see order-service `V1.002`).
- Breaking changes (rename/drop column): expand → migrate → contract in separate
  migrations, so older running instances keep working.
- Keep `deploy/postgres/init-databases.sql` idempotent.

## Naming conventions

Always name constraints explicitly. Postgres and H2 generate different default names, which breaks later `DROP CONSTRAINT`s.

| Object | Pattern |
|---|---|
| Primary key | `pk_<table>` |
| Foreign key | `fk_<table>_<col>` |
| Unique | `uq_<table>_<col>` |
| Check | `chk_<table>_<rule>` |
| Index | `idx_<table>_<col>` |

Declare indexes in both the Flyway migration and `@Table(indexes = ...)`.

## Type mappings

| Purpose | PostgreSQL | Java / JPA |
|---|---|---|
| Identifier | `UUID` | `UUID` |
| Timestamp | `TIMESTAMP WITH TIME ZONE` | `Instant` |
| Money | `NUMERIC(19,4)` | `BigDecimal` |
| Enum | `VARCHAR(30)` | `enum` + `@Enumerated(EnumType.STRING)` |

Never persist enum ordinals.

## Entity conventions

- Use `@Version` for optimistic locking.
- Maintain `created_at` and `updated_at` via `@PrePersist` and `@PreUpdate`.
- Enforce domain invariants within entity methods.

## Transactions

| Scope | Annotation |
|---|---|
| Service class | `@Transactional(readOnly = true)` |
| Write method | `@Transactional` |

`@Transactional` on a method called from the same class is ignored because the call
skips the proxy. Don't rely on it (see `services/order-service/AGENTS.md`).

## Repositories

- user-service, order-service: Spring Data interfaces in the `service` package.
- product-service: Spring Data stays in `<feature>.infrastructure`, behind a repository port in `domain`.
- Prefer derived queries; use `@Query` only when a derived query can't express it.
- Never expose repositories over REST (no Spring Data REST).
