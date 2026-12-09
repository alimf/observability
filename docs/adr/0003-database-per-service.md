# ADR-0003: Database per service, no shared data ownership

- Status: Accepted
- Date: 2026-12-09
- Related: ADR-0002, ADR-0006, [`service-boundaries.md`](../architecture/service-boundaries.md) §4

## Context

user-service and order-service already each have their own database, schema and login role
(`deploy/postgres/init-databases.sql`), and `CONNECT` is revoked from `PUBLIC`. Two more services are being added.
Reporting, joins across contexts and "quick" foreign keys would tempt anyone to read another service's tables, which
would couple their release cycles and schemas.

## Decision

We will keep exactly one owning service per database:

- Each service has its own PostgreSQL database, schema and login role:
  `product_db`/`product_schema`/`product_service` and `inventory_db`/`inventory_schema`/`inventory_service`,
  alongside the existing two. They may share a PostgreSQL **instance** locally. That's an operational choice, not
  data sharing.
- Only the owning service reads or writes its database. No other service, job or tool connects with its role.
- No foreign keys, views, triggers or replication across databases. References to another context are plain columns
  (a UUID or a SKU code) without referential integrity.
- Schema changes go only through the owning service's Flyway migrations.
- Data that must outlive changes in its owner is copied as a snapshot (ADR-0006). Data needed live is fetched through
  the owner's API.
- Analytics or reporting that need data from several contexts will use exported data or events, never direct
  database access. That will be a separate decision when needed.

## Consequences

- Each service can change its schema and release independently.
- No database-level referential integrity across contexts. An order can reference a SKU that's later discontinued.
  This is intended: the order keeps its snapshot.
- Cross-context queries ("orders per category") need an API composition or a read model. That's acceptable at this
  scale.
- `init-databases.sql` and `docker-compose.yml` must gain two roles and databases when the services are created.

## Alternatives considered

- **Shared database, schema per service:** easier joins, but nothing stops a service from reading another schema,
  and migrations become coordinated releases.
- **One shared schema:** rejected outright. It's the coupling this architecture exists to avoid.
