# Service boundaries: bounded contexts, data ownership and API contracts

| | |
|---|---|
| Status | Target architecture. Nothing here is implemented yet except the User and Order services as they exist today. |
| Date | 2026-12-09 |
| Builds on | [`docs/architecture-assessment.md`](../architecture-assessment.md) |
| Decisions | [`docs/adr/`](../adr/README.md), ADR-0002 to ADR-0008 |

This document defines what each service is responsible for, which data it alone owns, how services depend on each
other, and the shape of their APIs. It's the reference for building Product and Inventory and for changing Order.
Decisions with alternatives and trade-offs are recorded as ADRs and linked from each section.

## 1. Bounded contexts

| Context (service) | Subdomain type | Responsible for | Explicitly not responsible for |
|---|---|---|---|
| **Identity & Access** (`user-service`) | Generic | User accounts and credentials, roles, issuing access tokens, publishing signing keys (JWKS) | Orders, products, anything about what a user buys |
| **Catalogue & Pricing** (`product-service`) | Supporting | Products, **SKUs**, categories, sellable status, **current and scheduled prices** | Stock levels, reservations, order history, discounts per customer (out of scope) |
| **Inventory** (`inventory-service`) | Supporting | **Stock quantities** per SKU, **reservations** for orders, **stock adjustments** (receipts, corrections, damage, returns) with an audit trail | Prices, product descriptions, whether an order was paid |
| **Ordering** (`order-service`) | Core | Placing and cancelling orders, **orchestrating** pricing → reservation → payment, the order lifecycle, **immutable product and price snapshots** on each order, payment integration, the order assistant | Current catalogue data, current prices, stock levels |

The API gateway isn't a bounded context. It routes public paths to the owning service and holds no business logic or
data ([ADR-0002](../adr/0002-bounded-contexts-and-responsibilities.md)).

### 1.1 Ubiquitous language

| Term | Meaning | Owned by |
|---|---|---|
| Customer | The authenticated user placing orders. Identified by the token `sub` (user UUID). | Identity & Access (identity), Ordering (as `customerId`) |
| Product | A catalogue entry: SKU, name, description, current price, status. One SKU per product in v1; variants would add more. | Catalogue & Pricing |
| SKU | Stock-keeping unit: the sellable, countable unit. Immutable code, unique across the catalogue. The identifier other contexts use ([ADR-0005](../adr/0005-sku-as-cross-context-product-reference.md)). | Catalogue & Pricing |
| Category | A grouping of products, optionally nested. | Catalogue & Pricing |
| Price | The amount and currency a SKU sells for, valid from a point in time. | Catalogue & Pricing |
| Stock item | On-hand and reserved quantity of one SKU. Available = on hand − reserved. | Inventory |
| Reservation | Stock held for one order, all-or-nothing, until it's confirmed, released or it expires. | Inventory |
| Adjustment | A recorded change to on-hand stock with a reason (receipt, correction, damage, return). | Inventory |
| Order | A customer's purchase: lines, totals, status, payment outcome. | Ordering |
| Order line snapshot | SKU, product name and unit price **copied** at the time the order was placed. Never updated afterwards. | Ordering |

## 2. Context map

```mermaid
flowchart TB
    subgraph upstream["Upstream"]
        IA["Identity & Access<br/>user-service"]
        CP["Catalogue & Pricing<br/>product-service"]
        INV["Inventory<br/>inventory-service"]
    end
    subgraph core["Core"]
        ORD["Ordering<br/>order-service"]
    end
    PAY[("Payment provider<br/>external")]
    LLM[("Anthropic API<br/>external")]

    IA -->|"OHS / PL: JWT claims + JWKS<br/>all contexts conform"| CP
    IA -->|"OHS / PL: JWT claims + JWKS"| INV
    IA -->|"OHS / PL: JWT claims + JWKS"| ORD
    CP -->|"OHS: price quote API<br/>Ordering uses an ACL"| ORD
    INV -->|"OHS: reservation API<br/>Ordering uses an ACL"| ORD
    PAY -->|"ACL: PaymentClient"| ORD
    LLM -->|"ACL: Spring AI ChatClient"| ORD
```

Arrows point from **upstream** (supplier) to **downstream** (consumer). Relationship types:

- **Open Host Service / Published Language (OHS/PL):** Identity & Access publishes a stable token format (`sub`,
  `roles`, `iss`, `aud`) and a JWKS endpoint. Every other context conforms to it and never calls user-service per
  request.
- **Anti-Corruption Layer (ACL):** Ordering translates Product and Inventory responses into its own model
  (`PricedLine`, `ReservationResult`) inside its client adapters. No Product or Inventory DTOs leak into the Order
  domain.
- **Catalogue & Pricing and Inventory are separate ways:** they don't call each other. Inventory treats a SKU as an
  opaque code ([ADR-0005](../adr/0005-sku-as-cross-context-product-reference.md)).

## 3. Service dependencies

```mermaid
flowchart LR
    client(["Client"]) --> gw["api-gateway<br/>routing only"]
    gw --> us["user-service"]
    gw --> ps["product-service"]
    gw --> inv["inventory-service"]
    gw --> os["order-service"]

    os -->|"sync: price quote"| ps
    os -->|"sync: reserve / confirm / release"| inv
    os -.->|"JWKS (cached)"| us
    ps -.->|"JWKS (cached)"| us
    inv -.->|"JWKS (cached)"| us
    os -->|"authorize"| pay[("Payment provider")]
```

**Dependency rules** ([ADR-0004](../adr/0004-acyclic-service-dependencies.md)):

1. The graph is a DAG. Ordering is the **only orchestrator**. It may call Catalogue & Pricing and Inventory.
2. **No service calls order-service.** Product and Inventory never call each other.
3. user-service is depended on only for token verification keys (JWKS, cached), never per request and never for
   business data.
4. The gateway is a pure router: no service calls the gateway, and the gateway calls no business APIs itself.
5. Services share code only through `libs/common` (platform code, no domain types). A service module never depends on
   another service module.
6. Future asynchronous events must keep the same direction. For example, Product may publish `PriceChanged` and
   Inventory may consume `SkuDiscontinued`. Ordering may consume upstream events. An event flow that turns into a
   cycle is a design error.

| From → To | Kind | Purpose | Failure handling in caller |
|---|---|---|---|
| order → product | sync HTTP | Validate SKUs, get current prices and names for a cart | `503 PRODUCT_SERVICE_UNAVAILABLE`. The order isn't created. |
| order → inventory | sync HTTP | Reserve, confirm, release stock for an order | `409 INSUFFICIENT_STOCK` or `503 INVENTORY_SERVICE_UNAVAILABLE`. The order is saved as `REJECTED`/`FAILED`. Reservations expire on their own. |
| order → payment | sync (external) | Authorize payment | `502 PAYMENT_FAILED` / `503 PAYMENT_SERVICE_UNAVAILABLE`. The reservation is released. |
| product, inventory, order → user | JWKS fetch | Verify token signatures | Cached keys. A key-fetch failure only affects tokens with an unknown `kid`. |

## 4. Data ownership

Every service has its own PostgreSQL database, schema and login role, and is the **only writer and reader** of it
([ADR-0003](../adr/0003-database-per-service.md)). Cross-context references are plain values (a UUID or a SKU
code) with **no foreign keys across databases**. Another context's data is obtained through its API and, where it
must outlive changes, copied as a snapshot ([ADR-0006](../adr/0006-order-snapshots-product-and-price.md)).

| Service | Database / schema / role | Owns (source of truth) | Holds as reference or copy only |
|---|---|---|---|
| user-service | `user_db` / `user_schema` / `user_service` | users, credentials, roles | — |
| product-service | `product_db` / `product_schema` / `product_service` | products, SKUs, categories, prices | — |
| inventory-service | `inventory_db` / `inventory_schema` / `inventory_service` | stock items, reservations, adjustments | SKU codes (opaque), order ids (opaque correlation keys) |
| order-service | `order_db` / `order_schema` / `order_service` | orders, order lines, order status history, AI conversations | customer id (from token), SKU, product id, product name and unit price **snapshots** |

### 4.1 Logical data model per context

No relationship lines cross a context. References to another context are attributes.

```mermaid
erDiagram
    USERS {
        UUID id PK
        string email UK
        string password_hash
        string display_name
        string role
    }
```

```mermaid
erDiagram
    CATEGORIES ||--o{ PRODUCT_CATEGORIES : groups
    PRODUCTS ||--o{ PRODUCT_CATEGORIES : "belongs to"
    CATEGORIES |o--o{ CATEGORIES : "parent of"
    PRODUCTS ||--o{ PRICE_HISTORY : "priced over time (later)"
    PRODUCTS {
        UUID id PK
        string sku UK "immutable, cross-context id"
        string name
        string description
        decimal price_amount "null only in DRAFT or ARCHIVED"
        string price_currency
        string status "DRAFT ACTIVE INACTIVE ARCHIVED"
        bigint version
    }
    CATEGORIES {
        UUID id PK
        UUID parent_id FK
        string slug UK
        string name
    }
    PRODUCT_CATEGORIES {
        UUID product_id FK
        UUID category_id FK
    }
    PRICE_HISTORY {
        UUID product_id FK
        decimal amount
        string currency
        timestamp valid_from
    }
```

```mermaid
erDiagram
    STOCK_ITEMS ||--o{ STOCK_ADJUSTMENTS : "changed by"
    RESERVATIONS ||--|{ RESERVATION_LINES : holds
    STOCK_ITEMS {
        string sku PK "opaque SKU code"
        int on_hand "at least 0"
        int reserved "0 to on_hand"
        bigint version
    }
    STOCK_ADJUSTMENTS {
        UUID id PK
        string sku FK
        int delta
        string reason "RECEIPT CORRECTION DAMAGE RETURN"
        string actor
        timestamp created_at
    }
    RESERVATIONS {
        UUID id PK
        UUID order_id UK "opaque, idempotency key"
        string status "RESERVED CONFIRMED RELEASED EXPIRED"
        timestamp expires_at
    }
    RESERVATION_LINES {
        UUID reservation_id FK
        string sku
        int quantity
    }
```

```mermaid
erDiagram
    ORDERS ||--|{ ORDER_LINES : contains
    ORDERS ||--o{ ORDER_STATUS_HISTORY : records
    ORDERS {
        UUID id PK
        UUID customer_id "token subject"
        string status
        decimal total_amount
        string currency
        bigint version
    }
    ORDER_LINES {
        UUID order_id FK
        int line_no
        string sku "snapshot"
        UUID product_id "snapshot"
        string product_name "snapshot"
        decimal unit_price "snapshot"
        int quantity
        decimal line_total
    }
    ORDER_STATUS_HISTORY {
        UUID order_id FK
        string from_status
        string to_status
        string reason
        timestamp at
    }
```

## 5. Aggregates

An aggregate is the consistency boundary: one aggregate per transaction is the default, with each exception called out
below. Aggregates reference other aggregates **by id only**.

```mermaid
classDiagram
    direction LR
    namespace IdentityAccess {
        class User {
            <<aggregate root>>
            UUID id
            Email email
            PasswordHash passwordHash
            Role role
            register()
            changePassword()
        }
    }
    namespace CataloguePricing {
        class Product {
            <<aggregate root>>
            ProductId id
            Sku sku
            String name
            Money price
            ProductStatus status
            Set~UUID~ categoryIds
            changePrice(Money)
            activate()
            deactivate()
            archive()
        }
        class Category {
            <<aggregate root>>
            UUID id
            UUID parentId
            String slug
        }
    }
    namespace InventoryCtx {
        class StockItem {
            <<aggregate root>>
            Sku sku
            int onHand
            int reserved
            adjust(delta, reason)
            reserve(qty)
            release(qty)
            commit(qty)
        }
        class Reservation {
            <<aggregate root>>
            UUID id
            UUID orderId
            ReservationStatus status
            Instant expiresAt
            List~ReservationLine~ lines
            confirm()
            release()
            expire()
        }
    }
    namespace Ordering {
        class Order {
            <<aggregate root>>
            UUID id
            UUID customerId
            OrderStatus status
            List~OrderLine~ lines
            Money total
            markReserved()
            markPaid()
            reject(reason)
            fail(reason)
            cancel()
        }
        class OrderLine {
            <<value object>>
            Sku sku
            UUID productId
            String productName
            Money unitPrice
            int quantity
        }
        class Conversation {
            <<aggregate root>>
            String id
            UUID customerId
        }
    }
    Order "1" *-- "1..*" OrderLine
```

| Aggregate | Invariants it protects | Notes |
|---|---|---|
| `User` | Unique normalized email. Password only stored hashed. Role assigned by the system, never self-chosen. | Exists today. |
| `Product` | The SKU is unique, never changes and is never reused. The name and description are valid. The price is positive, in a real currency, with no more decimals than the currency uses. `ACTIVE`/`INACTIVE` products have a price. Lifecycle `DRAFT → ACTIVE ⇄ INACTIVE → ARCHIVED` (also `DRAFT → ARCHIVED`), and archived products are read-only. | **Implemented** in `catalogue.domain`, with use cases and `/api/v1/products` (§7.2: browse, detail, create, update, lifecycle; no `category`/`q` filters yet). The current price lives on the aggregate. Price history and scheduled prices are a later `pricing` feature. |
| `Category` | No cycles in the hierarchy. Unique slug. | Products reference categories by id. |
| `StockItem` | `0 ≤ reserved ≤ onHand`. Every on-hand change writes an adjustment record in the same transaction. | Adjustments are append-only records, not loaded with the aggregate. |
| `Reservation` | All-or-nothing over its lines. Exactly one reservation per `orderId`. Only valid transitions (below). | **Explicit exception:** creating, confirming or releasing a reservation updates the reservation and its `StockItem`s in **one local transaction**, to prevent overselling ([ADR-0007](../adr/0007-synchronous-order-orchestration-with-reservations.md)). |
| `Order` | Lines and snapshots are immutable after creation. Total = sum of line totals. Only valid transitions (below). The customer is the token subject. | Exists today with a single `amount`. It moves to lines when Ordering is integrated. |
| `Conversation` | Owned by one customer. Append-only. Bounded number of turns. | Exists today (Spring AI Session API). |

### 5.1 Lifecycles

```mermaid
stateDiagram-v2
    direction LR
    [*] --> DRAFT: create (price optional)
    DRAFT --> ACTIVE: activate, requires a price
    DRAFT --> ARCHIVED: archive
    ACTIVE --> INACTIVE: deactivate
    INACTIVE --> ACTIVE: activate
    INACTIVE --> ARCHIVED: archive
    ARCHIVED --> [*]
```

The product lifecycle above is implemented in `ProductStatus` and `Product`. Archived products are read-only, and
an active product must be deactivated before it can be archived.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> PENDING: order placed, priced, snapshots saved
    PENDING --> REJECTED: insufficient stock / SKU not sellable
    PENDING --> RESERVED: stock reserved
    PENDING --> FAILED: inventory unavailable / timeout
    RESERVED --> PAID: payment authorized, reservation confirmed
    RESERVED --> FAILED: payment declined or unavailable, reservation released
    RESERVED --> FAILED: reservation expired (reconciliation)
    PAID --> CANCELLED: customer cancels, stock returned
    REJECTED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

```mermaid
stateDiagram-v2
    direction LR
    [*] --> RESERVED: reserve (idempotent on orderId)
    RESERVED --> CONFIRMED: confirm, quantity leaves on hand
    RESERVED --> RELEASED: release, quantity back to available
    RESERVED --> EXPIRED: expires_at passed, cleanup job
    CONFIRMED --> [*]
    RELEASED --> [*]
    EXPIRED --> [*]
```

Returning stock for a cancelled, already confirmed order is an **adjustment** (`RETURN`) requested by Ordering, not a
reservation transition.

## 6. Order placement flow

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant G as api-gateway
    participant O as order-service
    participant P as product-service
    participant I as inventory-service
    participant Pay as Payment provider
    C->>G: POST /api/v1/orders {lines: [{sku, quantity}]}
    G->>O: route (Authorization forwarded)
    O->>P: POST /internal/v1/price-quotes {skus}
    P-->>O: sku, productId, name, unitPrice, currency, sellable
    O->>O: tx: save Order PENDING with line snapshots and total
    O->>I: POST /internal/v1/reservations {orderId, lines} (idempotent)
    alt insufficient stock
        I-->>O: 409 INSUFFICIENT_STOCK
        O->>O: tx: REJECTED
        O-->>C: 409 INSUFFICIENT_STOCK
    else reserved
        I-->>O: 201 RESERVED, expiresAt
        O->>O: tx: RESERVED
        O->>Pay: authorize(orderId, total), idempotency key orderId
        alt authorized
            O->>I: POST /internal/v1/reservations/{orderId}/confirm
            O->>O: tx: PAID
            O-->>C: 201 Created, PAID
        else declined or unavailable
            O->>I: POST /internal/v1/reservations/{orderId}/release
            O->>O: tx: FAILED
            O-->>C: 502 PAYMENT_FAILED / 503
        end
    end
```

Each `tx` is a short local transaction. No remote call happens inside a database transaction. A reconciliation job in
Ordering resolves orders left in `PENDING` or `RESERVED` after a crash, and Inventory's expiry job frees abandoned
reservations ([ADR-0007](../adr/0007-synchronous-order-orchestration-with-reservations.md)).

## 7. High-level API contracts

Conventions for all services ([ADR-0008](../adr/0008-internal-apis-and-service-authentication.md)):

- **Public APIs** live under `/api/v1/...`, are routed by the gateway and authenticated with end-user tokens.
- **Internal APIs** live under `/internal/v1/...`. They're **never routed by the gateway** and require a service
  token (`SERVICE` role).
- Errors are RFC 9457 `ProblemDetail` with a stable `code`. Lists are paginated (`page`, `size` ≤ 100). Ids are
  UUIDs except SKUs (codes).
- Every state-changing internal call is **idempotent** on a natural key (`orderId`) or an `Idempotency-Key` header.
- Breaking changes need a new version prefix. Fields are only ever added within a version.

### 7.1 Identity & Access (`user-service`, exists)

| Method | Path | Caller | Auth | Purpose |
|---|---|---|---|---|
| POST | `/api/v1/users` | client | public | Register (role `USER`) |
| POST | `/api/v1/auth/login` | client | public | Issue an access token |
| GET | `/api/v1/users/me` | client | user | Own profile |
| GET | `/.well-known/jwks.json` | all services | public | Token verification keys |
| POST | `/api/v1/auth/token` (proposed) | services | client credentials | Service tokens with role `SERVICE` ([ADR-0008](../adr/0008-internal-apis-and-service-authentication.md)) |

### 7.2 Catalogue & Pricing (`product-service`, new)

| Method | Path | Caller | Auth | Purpose |
|---|---|---|---|---|
| GET | `/api/v1/products?category=&q=&page=&size=` | client | public | Browse active products with current prices |
| GET | `/api/v1/products/{productId}` | client | public | Product detail with SKUs and current prices |
| GET | `/api/v1/categories` | client | public | Category tree |
| POST / PATCH | `/api/v1/products`, `/api/v1/products/{productId}` | admin | `ADMIN` | Create or update a product and its SKUs. Activate or discontinue. |
| POST / PATCH | `/api/v1/categories`, `/api/v1/categories/{id}` | admin | `ADMIN` | Manage categories |
| PUT | `/api/v1/skus/{sku}/prices` | admin | `ADMIN` | Schedule a price (`amount`, `currency`, `validFrom`) |
| POST | `/internal/v1/price-quotes` | order-service | `SERVICE` | Price a set of SKUs **now** (read-only, so naturally idempotent) |

```jsonc
// POST /internal/v1/price-quotes
{ "skus": ["TSHIRT-RED-M", "MUG-001"] }
// 200 OK
{
  "quotedAt": "2026-12-09T10:15:00Z",
  "items": [
    { "sku": "TSHIRT-RED-M", "productId": "…", "name": "T-shirt red M", "unitPrice": "19.9900",
      "currency": "EUR", "sellable": true },
    { "sku": "MUG-001", "productId": "…", "name": "Mug", "unitPrice": "8.5000",
      "currency": "EUR", "sellable": false }
  ]
}
// Unknown SKUs: 422 UNKNOWN_SKU with "errors": [{"sku": "..."}]
```

### 7.3 Inventory (`inventory-service`, new)

| Method | Path | Caller | Auth | Purpose |
|---|---|---|---|---|
| GET | `/api/v1/stock/{sku}` | client | public or user (open question) | Availability (`available`, `inStock`). Exact on-hand counts only for `ADMIN`. |
| GET | `/api/v1/stock?sku=...` | admin | `ADMIN` | Stock levels for many SKUs |
| POST | `/api/v1/stock/{sku}/adjustments` | admin | `ADMIN` | Record a receipt, correction or damage (`delta`, `reason`). Needs an `Idempotency-Key`. |
| GET | `/api/v1/stock/{sku}/adjustments` | admin | `ADMIN` | Adjustment history |
| POST | `/internal/v1/reservations` | order-service | `SERVICE` | Reserve all lines for an order, or none. Idempotent on `orderId`. |
| POST | `/internal/v1/reservations/{orderId}/confirm` | order-service | `SERVICE` | Confirm: reserved quantity leaves on-hand. Idempotent. |
| POST | `/internal/v1/reservations/{orderId}/release` | order-service | `SERVICE` | Release a reservation. Idempotent. Releasing a confirmed reservation is a `409`. |
| POST | `/internal/v1/returns` | order-service | `SERVICE` | Return stock for a cancelled paid order (`RETURN` adjustment). Idempotent on `orderId`. |

```jsonc
// POST /internal/v1/reservations
{ "orderId": "…", "lines": [ { "sku": "TSHIRT-RED-M", "quantity": 2 } ] }
// 201 Created (200 with the same body when repeated)
{ "orderId": "…", "status": "RESERVED", "expiresAt": "2026-12-09T10:30:00Z" }
// 409 INSUFFICIENT_STOCK
{ "code": "INSUFFICIENT_STOCK", "lines": [ { "sku": "TSHIRT-RED-M", "requested": 2, "available": 1 } ] }
```

### 7.4 Ordering (`order-service`, changes)

| Method | Path | Caller | Auth | Purpose |
|---|---|---|---|---|
| POST | `/api/v1/orders` | client | user | **Changed:** `{lines: [{sku, quantity}]}` replaces `{amount}`. Prices come from Catalogue, never from the client. The response includes lines, total and status. |
| GET | `/api/v1/orders`, `/api/v1/orders/{id}` | client | user (owner) | Unchanged semantics. Lines show snapshot values. |
| PATCH | `/api/v1/orders/{id}` | client | user (owner) | `{status: CANCELLED}`, now also returns stock through Inventory |
| POST | `/api/v1/chat` | client | user | Unchanged |

Order-service exposes **no internal API**. Nothing calls it, so the dependency graph stays acyclic.

## 8. Gateway routing (target)

| Path | Service |
|---|---|
| `/api/v1/auth/**`, `/api/v1/users/**` | user-service |
| `/api/v1/products/**`, `/api/v1/categories/**`, `/api/v1/skus/**` | product-service |
| `/api/v1/stock/**` | inventory-service |
| `/api/v1/orders/**`, `/api/v1/chat` | order-service |
| `/internal/**` | **not routed** (explicitly denied) |

## 9. Guardrails against coupling

| Rule | How it's checked |
|---|---|
| No shared database or tables | One role per database. `CONNECT` is revoked from `PUBLIC` (`init-databases.sql`). Review: no datasource URL points at another service's database. |
| No cross-database foreign keys | Reviewing migrations. References to other contexts are plain columns. |
| No service-module dependencies | Proposed build check: fail the build if a `services/*` module declares `project(':services:...')`. |
| No dependency cycles | Only order-service has outbound business clients. A new client in another service needs an ADR that updates ADR-0004. |
| No domain types in `libs/common` | Existing `libs/common` rule (platform code only). |
| Internal APIs stay internal | Gateway has no `/internal/**` route. Internal endpoints require the `SERVICE` role. |

## 10. Open questions

These are still open. ADRs marked *Proposed* give a recommended answer.

1. Single stock location (assumed) or several warehouses? Several would change the `StockItem` key to
   `(sku, locationId)`.
2. Single currency for the whole shop (assumed, for example `EUR`) or a currency per market?
3. Is stock availability public, or only visible to signed-in users?
4. Reservation time to live (proposed: 15 minutes) and whether partial fulfilment is ever acceptable (proposed: no).
5. How the first `ADMIN` is created (proposed: bootstrap from configuration).
