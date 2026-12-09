# ADR-0007: Synchronous order orchestration with expiring stock reservations

- Status: Proposed
- Date: 2026-12-09
- Related: ADR-0004, ADR-0006, [`architecture-assessment.md`](../architecture-assessment.md) R1, R4, R6, R7, D1, D9;
  [`service-boundaries.md`](../architecture/service-boundaries.md) §5.1, §6

## Context

Placing an order now spans three systems: Inventory (stock), the payment provider, and Ordering's own database. A
distributed transaction isn't available or wanted. Today the payment call runs inside the order's database
transaction, and `FAILED` orders are rolled back rather than saved (assessment R1). That model can't release stock
when payment fails. The stack has no message broker.

## Decision

We will orchestrate order placement **synchronously from order-service** as a saga with compensations. Stock is held
through **expiring reservations**:

1. Ordering prices the lines (ADR-0006), saves the order as `PENDING` in a short local transaction, then calls
   Inventory to reserve all lines. A reservation is all-or-nothing and idempotent on `orderId`.
2. On success it saves `RESERVED`, then authorizes the payment with `orderId` as the idempotency key.
   **No remote call happens inside a database transaction.**
3. If payment succeeds, Ordering confirms the reservation and saves `PAID`. If it fails, Ordering releases the
   reservation and saves `FAILED`. If stock is insufficient, the order is saved as `REJECTED`.
4. **Every reservation has `expiresAt`** (proposed: 15 minutes). Inventory releases expired reservations in a
   scheduled job. So stock is never held forever, even if Ordering crashes mid-flow.
5. A **reconciliation job** in Ordering finds orders stuck in `PENDING`/`RESERVED` past the reservation lifetime.
   It re-sends confirm or release, or marks them `FAILED`. Because every step is idempotent, repeating one is safe.
6. Inside Inventory, a reservation and the stock items it touches are updated in **one local transaction**. The
   update uses an optimistic version check or a conditional update
   (`reserved = reserved + :q WHERE on_hand - reserved >= :q`). This is a deliberate exception to "one aggregate per
   transaction", made to rule out overselling.
7. Retries apply only to transient failures (I/O errors, timeouts, `502`/`503`/`504`). Business outcomes
   (`409 INSUFFICIENT_STOCK`, a payment decline) are never retried (assessment R4).

## Consequences

- The flow can be followed end to end in a single trace in Tempo, with no broker to operate.
- Placing an order needs Catalogue and Inventory to be available. Their outages turn into `503`s, without corrupting
  data.
- Order-service needs a transaction refactor (separate beans or `TransactionTemplate`), new states (`PENDING`,
  `RESERVED`, `REJECTED`), status history, and the reconciliation job. That's a prerequisite before the integration.
- Stock can look reserved for up to the reservation lifetime after a crash. That's acceptable.
- The unused `OrderStatus.PAYMENT_PENDING` is replaced by `PENDING`/`RESERVED`.

## Alternatives considered

- **Event-driven choreography with an outbox and a broker (Kafka or RabbitMQ):** better decoupling and throughput,
  but it adds infrastructure and makes the flow harder to follow. A good later step: the idempotent, state-machine
  design here carries over directly.
- **Reserve after payment:** risks taking money for stock that isn't there, and needs refunds.
- **Decrement stock directly with no reservation:** no clean way to undo it when payment fails, and no protection
  against abandoned flows.
