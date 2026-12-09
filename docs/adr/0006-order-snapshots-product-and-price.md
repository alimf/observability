# ADR-0006: Orders keep immutable product and price snapshots

- Status: Accepted
- Date: 2026-12-09
- Related: ADR-0002, ADR-0003, ADR-0005, [`service-boundaries.md`](../architecture/service-boundaries.md) §4.1, §7.2

## Context

An order must show what the customer bought and paid, even after the product is renamed, re-priced or discontinued.
Today the client sends the order amount itself (`CreateOrderRequest.amount`), so the price isn't validated against
anything. With a catalogue, the price must come from Catalogue & Pricing. But Ordering must not depend on
Catalogue to display old orders (ADR-0003, ADR-0004).

## Decision

We will copy the relevant product and price data into each order line when the order is placed, and never update it:

- Order lines store `sku`, `productId`, `productName`, `unitPrice`, `currency`, `quantity` and `lineTotal`. The
  order stores `totalAmount` and `currency`.
- Values come from Catalogue's price-quote API at placement time. **The client sends only SKUs and quantities,
  never prices.**
- Snapshots are immutable. Reading orders never calls Catalogue.
- Money uses `BigDecimal` with scale 4 in storage and an explicit currency. Totals are computed by the `Order`
  aggregate, not by the client or the controller.

## Consequences

- Order history is correct and self-contained, and keeps working if Catalogue is down.
- A small amount of data is duplicated per order line. That's intended.
- The `POST /api/v1/orders` contract changes from `{amount}` to `{lines: [{sku, quantity}]}`. That's a breaking
  change. It either goes into `v1` in one coordinated change (no external clients today) or into `v2`. This is still
  an open question.
- If a price changes between quoting and saving, the order uses the quoted price. With a quote and save a few
  milliseconds apart, that's acceptable. A guaranteed price-hold window would be a new decision.

## Alternatives considered

- **Reference only the product id and read the price when needed:** history would change when prices change, and
  every order view would depend on Catalogue.
- **Keep the client-supplied amount and validate it:** still trusts input the server can compute itself, and gives
  no line-level history.
