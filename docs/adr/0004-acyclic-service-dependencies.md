# ADR-0004: Acyclic service dependencies with Ordering as the only orchestrator

- Status: Accepted
- Date: 2026-12-09
- Related: ADR-0002, ADR-0007, ADR-0008, [`service-boundaries.md`](../architecture/service-boundaries.md) §3

## Context

Today no service calls another, apart from fetching the JWKS. Placing an order with products needs prices from
Catalogue and stock from Inventory. Without rules, dependencies tend to grow in both directions: Inventory asking
Catalogue whether a SKU exists, Catalogue asking Inventory for stock to show "in stock", Inventory calling Ordering
when a reservation expires. Cycles like these make services impossible to deploy, test or reason about independently,
and they create failure loops.

## Decision

We will keep the service dependency graph a directed acyclic graph:

1. **Ordering is the only orchestrator.** It may call Catalogue & Pricing and Inventory synchronously.
2. **Nothing calls order-service.** It exposes only public, customer-facing APIs.
3. **Catalogue & Pricing and Inventory never call each other** and call no other service, except fetching the JWKS.
4. **Identity & Access is a leaf.** Others depend on it only for cached signing keys, never per request or for
   business data.
5. **The gateway only routes.** No service calls the gateway.
6. **No build dependencies between service modules.** Shared code lives only in `libs/common`.
7. **Events follow the same direction.** A future event-based integration must not create a cycle once synchronous
   and asynchronous edges are combined.

A new dependency edge between services needs a new ADR that updates this one.

## Consequences

- Product and Inventory can be built, tested and deployed without the other services (they only need a JWKS URL).
- A customer-facing combined view (product with availability) is composed by the client, or later by a dedicated
  read model or backend-for-frontend. It's never built by Product calling Inventory.
- Inventory can't check that a SKU exists in the catalogue. Reservations come only from Ordering, which has already
  validated the SKUs, and admin stock adjustments accept any SKU code (ADR-0005).
- Expired reservations aren't pushed to Ordering. Ordering finds them itself with a reconciliation job (ADR-0007).

## Alternatives considered

- **Choreography with events, no orchestrator:** no central coordinator. But the order flow becomes harder to
  follow and needs a message broker that isn't in the stack yet. It can come later without breaking these rules.
- **Inventory validates SKUs against Catalogue:** stronger data quality, but it adds a runtime edge, and the
  validation already happens in Ordering.
