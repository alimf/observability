# ADR-0005: SKU code as the cross-context product reference

- Status: Proposed
- Date: 2026-12-09
- Related: ADR-0002, ADR-0004, ADR-0006, [`service-boundaries.md`](../architecture/service-boundaries.md) §1.1, §5

## Context

Inventory and Ordering need to refer to "the thing being sold and counted". Catalogue & Pricing owns two candidate
identifiers: the product id (a UUID for the catalogue entry) and the SKU (the sellable, countable unit). A product
can later gain variants (size, colour), each its own SKU with its own stock and possibly its own price. Choosing the
product id now would force Inventory and Ordering to change their keys when variants arrive.

## Decision

We will use the **SKU code** as the identifier shared between contexts:

- A SKU code is a string (for example `TSHIRT-RED-M`), unique across the catalogue, **immutable**, and never reused,
  even after the SKU is discontinued.
- In v1 the `Product` aggregate has exactly one SKU (value object `Sku`) and its current price (`Money`). If variants
  arrive, SKUs become entities inside `Product`, with a price per SKU. Inventory and Ordering are unaffected either way.
- Inventory keys stock items by SKU code and treats it as an opaque string. It doesn't validate it against the
  catalogue (ADR-0004).
- Ordering's line snapshots store the SKU code and the product id, so both can be shown later (ADR-0006).

## Consequences

- Variants can be added in Catalogue alone.
- SKU codes must be validated carefully on creation (format, uniqueness). A typo is permanent, because codes can't be
  renamed. A mistaken SKU is discontinued and replaced.
- An admin can create stock for a SKU that doesn't exist in the catalogue. It's harmless, because it can never be
  ordered, but it should be visible in an admin report.

## Alternatives considered

- **Product id (UUID) everywhere:** simpler now, but it breaks once there are variants.
- **A separate SKU UUID plus the code:** more indirection with no benefit as long as codes are immutable.
