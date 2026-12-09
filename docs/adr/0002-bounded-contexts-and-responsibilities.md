# ADR-0002: Four bounded contexts and their responsibilities

- Status: Accepted
- Date: 2026-12-09
- Related: ADR-0003, ADR-0004, ADR-0006, [`service-boundaries.md`](../architecture/service-boundaries.md) §1

## Context

The system has Identity (user-service) and Ordering (order-service). An order today is a single client-supplied
amount with no products. Adding a catalogue and stock management means deciding which service owns which business
capability, so that each concept has exactly one owner and no service becomes a dumping ground.

## Decision

We will have four bounded contexts, each implemented by exactly one service:

| Context | Service | Owns |
|---|---|---|
| Identity & Access | `user-service` | Users, credentials, roles, token issuing, signing keys |
| Catalogue & Pricing | `product-service` | Products, SKUs, categories, prices (current and scheduled) |
| Inventory | `inventory-service` | Stock quantities, reservations, stock adjustments |
| Ordering | `order-service` | Order orchestration and lifecycle, historical product and price snapshots, payment integration, order assistant |

Rules that follow from it:

- A concept has one owning context. Other contexts refer to it by identifier and, where needed, keep a snapshot
  (ADR-0006). They never keep a live copy that they treat as the truth.
- Ordering is the core domain, and the only one that combines the others to fulfil a business process (ADR-0004).
- The API gateway is infrastructure, not a context: routing only, no business rules or data.
- `libs/common` holds platform code only (security, errors, logging), never domain types of any context.

## Consequences

- Product and Inventory can change independently. A new price rule doesn't touch stock code, and a warehouse
  change doesn't touch the catalogue.
- Ordering depends on two upstream contexts at runtime, so their availability affects placing an order. ADR-0007
  covers how failures are handled.
- Pricing stays in Catalogue. Customer-specific pricing, promotions or tax would be a new decision, and possibly a
  separate context.

## Alternatives considered

- **Product and Inventory in one service:** simpler at first. But stock changes far more often than catalogue data,
  needs stronger consistency, and has different users (warehouse vs merchandising). Splitting later would mean
  migrating data out of a shared schema.
- **Pricing in Ordering:** keeps prices next to their use. But it mixes the "what does it cost now" catalogue concern
  with the "what did it cost then" order history concern. The latter is covered by snapshots (ADR-0006).
- **Separate Pricing service:** too fine-grained for current needs. Pricing has no rules yet beyond amount and
  validity period.
