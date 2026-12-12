# Architecture assessment: current state and Product/Inventory integration

| | |
|---|---|
| Date | 2026-12-09 |
| Baseline | `main` at commit `2a69f67` |
| Scope | `services/api-gateway`, `services/user-service`, `services/order-service`, `libs/common`, `deploy/`, build files |
| Method | Static review of source, configuration and build files. The build and tests were not run for this assessment. |

## 1. Summary

The repository is a Gradle multi-module monorepo with three Spring Boot 4.2 services on Java 27 and one shared
library. It is well structured for its stated purpose, exercising an OpenTelemetry-based observability stack. It has
database-per-service isolation, stateless RS256 JWTs verified locally by each service, a uniform RFC 9457 error
format, and vendor-neutral telemetry through an OTel Collector.

What matters most for adding Product and Inventory services:

1. **There are no service-to-service HTTP calls today.** The only outbound calls are the JWKS fetch and the
   Anthropic API. Product and Inventory would introduce the first synchronous inter-service calls. That brings
   choices the codebase has never had to make: the HTTP client, timeouts, retries, service authentication and
   partial failure handling.
2. **An order today is a single client-supplied `amount`.** There are no line items, products or prices.
   Integrating a catalog changes the order domain model and the `POST /api/v1/orders` contract.
3. **The order flow is only partly ready for a multi-step workflow.** Since 2026-12-12 the order is committed before the
   payment and `FAILED` orders are kept. Reserving stock before payment still needs more intermediate states and a
   reconciliation job for interrupted orders.
4. **There's no service discovery, container images or CI.** That's fine for three services run with `bootRun`.
   With five, it becomes the main operational friction.

Recommended path: add `product-service` (:8083) and `inventory-service` (:8084) as new modules in this monorepo,
using the existing conventions. Order-service then coordinates a synchronous, idempotent reserve → pay →
confirm/release flow (section 4). Before that, fix the order transaction design (risk R1) and settle the decisions
in section 6.

## 2. Current architecture

```mermaid
flowchart LR
    client([Client]) --> gw[api-gateway :8080<br/>Spring Cloud Gateway, WebFlux]
    gw -->|/api/v1/auth/**, /api/v1/users/**| us[user-service :8081]
    gw -->|/api/v1/orders/**, /api/v1/chat| os[order-service :8082]
    os -. JWKS fetch, cached .-> us
    os -->|Spring AI ChatClient| anthropic[(Anthropic API)]
    os --> pay[SimulatedPaymentClient<br/>in-process]
    us --> udb[(user_db / user_schema)]
    os --> odb[(order_db / order_schema)]
    us & os & gw -- OTLP via Java agent --> col[OTel Collector :4318]
    col --> tempo[Tempo] & prom[Prometheus] & loki[Loki]
    prom --> am[Alertmanager]
    grafana[Grafana :3000] --> tempo & prom & loki
```

### 2.1 Modules and package structure

| Module | Type | Package root | Packages |
|---|---|---|---|
| `libs/common` | `java-library`, Spring auto-configuration | `org.alim.common` | `security`, `web` |
| `services/user-service` | Boot app, servlet | `org.alim.user` | `api`, `config`, `domain`, `observability`, `service` |
| `services/order-service` | Boot app, servlet | `org.alim.order` | `api`, `assistant`, `domain`, `observability`, `service` |
| `services/api-gateway` | Boot app, reactive | `org.alim.gateway` | flat (`GatewayApplication`, `RequestIdFilter`) |

The layering is consistent across services. `api` holds controllers, request/response records and the service's
`@Order(0)` exception advice. `service` holds transactional services, Spring Data repositories and outbound
client interfaces. `domain` holds entities, enums and domain exceptions. `observability` holds one OTel metrics
component per service. One deviation from strict layering: services return `api` response records
(`OrderResponse.from(entity)`), so `service` depends on `api`. That's a deliberate simplification and it's documented
in `.claude/rules/java-code-style.md`.

### 2.2 Build tooling and dependency versions

| Item | Value | Where |
|---|---|---|
| Build tool | Gradle 9.7.1 (wrapper), Groovy DSL, no version catalog | `gradle/wrapper/gradle-wrapper.properties`, `build.gradle` |
| Java | Toolchain 27, `options.release = 27` | root `build.gradle` |
| Spring Boot | 4.2.0 (Spring Framework 7.1, Jackson 3) | root `build.gradle` plugin |
| Dependency management plugin | 1.1.7 | root `build.gradle` |
| Spring Cloud | 2026.0.0 BOM (Gateway server-webflux) | root `build.gradle` |
| Spring AI | 2.1.0 BOM (Anthropic starter, session-jdbc) | root `build.gradle`, order-service |
| Resilience4j | `resilience4j-spring-boot4` 2.4.0, pinned (not in a BOM) | order-service |
| OpenTelemetry | Java agent 2.34.0, instrumentation-annotations 2.34.0, API from Boot BOM | root `build.gradle`, `libs/common` |
| Lombok | 1.18.48, pinned | root `build.gradle` |
| Database | PostgreSQL 16 (driver from BOM), Flyway with `flyway-database-postgresql` | services |
| Tests | JUnit 5, Spring Boot test, `spring-boot-starter-webmvc-test`, spring-security-test, H2 | services |

Two pins have to move together but nothing enforces it: the OTel agent version and the
`opentelemetry-instrumentation-annotations` version (both 2.34.0, in different files).

### 2.3 Database configuration

- **Database per service.** `user_db`/`user_schema` (role `user_service`) and `order_db`/`order_schema` (role
  `order_service`) on one PostgreSQL 16 instance. `deploy/postgres/init-databases.sql` runs on every `compose up`
  as the one-shot `postgres-init` service. It creates roles and databases if missing, resets passwords, and revokes
  `CONNECT` from `PUBLIC`.
- **Migrations:** Flyway per service (`V1.001__...`), `create-schemas: true`, Hibernate `ddl-auto: validate`,
  `open-in-view: false`.
- **Entities:** UUID ids, `@Version` optimistic locking, `created_at`/`updated_at` via JPA callbacks, enums as
  strings. The order amount is `NUMERIC(19,4)`, with no currency column.
- **Order-service also stores AI conversation memory** (`AI_SESSION*` tables, Flyway `V1.002`), cleaned up by an
  `@Scheduled` job.
- **Connection pool:** Hikari defaults (no explicit pool sizing).
- **Credentials:** default passwords equal the role names (local only), and the Postgres admin password defaults to
  `observability`.

### 2.4 Security

| Aspect | Current design |
|---|---|
| Identity provider | user-service issues RS256 access tokens (`sub` = user UUID, `roles` claim, `iss`, `aud`, 1h TTL) and publishes `/.well-known/jwks.json`. No refresh tokens or revocation. |
| Keys | PEMs from `JWT_PRIVATE_KEY`/`JWT_PUBLIC_KEY`, or an ephemeral key pair generated at startup if they're unset (dev only). The `kid` is the key thumbprint. |
| Resource servers | `libs/common` provides a stateless `SecurityFilterChain`: CSRF off, `/actuator/**` open, `app.security.public-paths` open, everything else authenticated. `roles` claim → `ROLE_*`. 401/403 returned as ProblemDetail. |
| Token validation | order-service validates the signature against user-service's JWKS (`jwk-set-uri`), plus issuer and audience as claim checks. No OIDC discovery. |
| Authorization | Ownership by query (`findByIdAndCustomerId`). Another user's order is a `404`. No method security. A `Role.ADMIN` value exists but nothing assigns or checks it. |
| Gateway | No authentication, rate limiting or CORS. It forwards `Authorization` untouched (zero trust: every service enforces auth itself). |
| Passwords | Delegating encoder (`{bcrypt}`). Login runs a dummy bcrypt check for unknown emails, so both outcomes return the same `INVALID_CREDENTIALS`. |
| Service-to-service auth | None. There are no internal calls yet. |

### 2.5 Service discovery and routing

There's no service discovery (no Eureka, Consul or Kubernetes). The gateway uses static routes in
`application.yaml` with URLs from `USER_SERVICE_URL`/`ORDER_SERVICE_URL`, defaulting to `localhost`. Global
timeouts are 2s connect and 10s response. order-service finds user-service's JWKS through `USER_SERVICE_JWKS_URI`.
No load balancing is configured (`lb://` isn't used).

### 2.6 HTTP clients and resilience

- **No inter-service HTTP client exists.** Outbound calls are the JWKS fetch (Spring Security's Nimbus decoder,
  cached) and the Anthropic SDK through Spring AI (60s timeout, 2 SDK retries).
- **Payment** is an in-process `SimulatedPaymentClient` behind the `PaymentClient` interface. It's wrapped with
  `@Retry` (3 attempts, 200ms wait) and `@CircuitBreaker` (window 20, min 10 calls, 50% threshold, 10s open), both
  named `paymentClient`, plus `@WithSpan`. No exception filters are configured, so business declines are retried and
  count as circuit-breaker failures (risk R4).
- There's no bulkhead or time limiter.

### 2.7 Observability

- **Instrumentation:** code uses only the OpenTelemetry API. The SDK is the OTel Java agent, attached by
  `bootRun` with `deploy/otel/agent.properties`. It handles HTTP server/client, JDBC, Hikari, JVM and Logback.
  Metrics are exported every 10s, and the MDC `requestId` is attached to log records.
- **Pipeline:** OTLP → Collector (`memory_limiter`, `resource/defaults`, `batch`), then traces → Tempo (24h
  retention), metrics → Prometheus OTLP receiver, logs → Loki (7-day retention, `trace_id`/`requestId` as structured
  metadata). Grafana is provisioned with trace↔log links. Alertmanager has an intentionally empty receiver.
- **Business metrics:** `users.registered` and `users.logins{outcome}`. `orders.created`,
  `orders.creation.failures`, `orders.payment.success`, `orders.creation.duration` and the gauge
  `resilience4j.circuitbreaker.state`.
- **Alerts** (`deploy/prometheus/alerts.yml`): `ServiceDown` (hard-coded `job` list), `HighLoginFailureRate`,
  `HighOrderFailureRate`, `HighOrderCreationLatencyP99`, `PaymentCircuitBreakerOpen`. One dashboard:
  `orders-dashboard.json`.
- **Logs:** ECS JSON on the console. `RequestLoggingFilter` writes one line per request and propagates
  `X-Request-Id`, which the gateway's `RequestIdFilter` guarantees.

### 2.8 Testing

| Module | Tests |
|---|---|
| `libs/common` | `RequestLoggingFilterTest` |
| user-service | `UserServiceApplicationTests`, `AuthFlowTest` (register → login → `/me`, JWKS, indistinguishable failures) |
| order-service | `OrderControllerTest`, `JwtVerificationTest` (real decoder vs local JWKS server), `ChatControllerTest`, `OrderAssistantTest`, `ConversationStoreTest`, `OrderServiceTest`, context test |
| api-gateway | `GatewayApplicationTests`, `RequestIdFilterTest` |

Tests run on H2 in PostgreSQL mode with no external services. `PaymentClient` and `OrderAssistant`/`ChatModel` are
mocked. There are no Testcontainers (real PostgreSQL), gateway route tests, consumer/provider contract tests, or
load tests.

### 2.9 Docker and local runtime

- `docker-compose.yml` runs only infrastructure: `postgres:16-alpine` (+ `postgres-init`),
  `prom/prometheus:v2.54.1`, `prom/alertmanager:v0.27.0`, `grafana/tempo:2.6.1` (+ `tempo-init`),
  `grafana/loki:3.7.9`, `otel/opentelemetry-collector-contrib:0.116.1` and `grafana/grafana:11.2.0`.
- **The services aren't containerized.** There's no Dockerfile, `bootBuildImage` configuration or Compose entry.
  They run on the host with `./gradlew :services:<name>:bootRun`, the only place the OTel agent is attached.
- Most ports bind to all interfaces (Postgres 5432, Prometheus 9090, Grafana 3000, Alertmanager 9093,
  Tempo 3200, OTLP 4317/4318). Loki and the collector health port bind to localhost.
- No CI pipeline (`.github/` is absent).

## 3. Strengths to preserve

- Clear module boundaries and a consistent package layout that new services can copy unchanged.
- Database-per-service isolation, enforced at the role level, not just by convention.
- Local token verification (no per-request call to user-service), ownership-by-query, and a uniform error contract.
- Vendor-neutral telemetry. A new service gets traces, metrics and logs just by being a Gradle `services/*` module,
  because `OTEL_SERVICE_NAME` comes from the project name.
- Agent instructions and conventions (`AGENTS.md`, `.claude/rules/`) that describe exactly how to add a service.

## 4. Proposal: integrating Product Service and Inventory Service

> **Superseded in part (2026-12-09):** boundaries, identifiers and API paths are now defined in
> [`architecture/service-boundaries.md`](architecture/service-boundaries.md) and [`adr/`](adr/README.md). In
> particular, Inventory is keyed by **SKU code**, not product id (ADR-0005). Internal endpoints live under
> `/internal/v1/...` (ADR-0008). Where this section and those documents disagree, those documents win.

### 4.1 Responsibilities and boundaries

| | Product Service | Inventory Service |
|---|---|---|
| Owns | Catalog: product identity, SKU, name, description, **price and currency**, active/discontinued status | Stock per product: on-hand quantity, reserved quantity, **reservations** tied to an order |
| Doesn't own | Stock levels, order history | Prices, product descriptions |
| Module, port, package | `services/product-service`, :8083, `org.alim.product` | `services/inventory-service`, :8084, `org.alim.inventory` |
| Database | `product_db` / `product_schema`, role `product_service` | `inventory_db` / `inventory_schema`, role `inventory_service` |
| Depends on | user-service JWKS only | user-service JWKS. Product ids are opaque references; no cross-database FK. |
| Called by | Clients (catalog browsing), order-service (price and status lookup) | order-service (reserve/confirm/release). Clients only for read-only availability, if wanted. |

"Independent" here means each service deploys separately, owns its schema, and shares only `libs/common`. Neither
service calls the other on the request path. Inventory treats a product id as an opaque key. Keeping Inventory in
step with new or discontinued products is a decision (D6).

### 4.2 Data model sketch

```text
product_schema.products
  id UUID PK, sku VARCHAR(64) UNIQUE, name VARCHAR(200), description TEXT,
  price NUMERIC(19,4) CHECK (price > 0), currency CHAR(3), status VARCHAR(30),   -- ACTIVE | DISCONTINUED
  version BIGINT, created_at, updated_at

inventory_schema.stock_items
  product_id UUID PK, on_hand INT CHECK (on_hand >= 0), reserved INT CHECK (reserved >= 0 AND reserved <= on_hand),
  version BIGINT, updated_at

inventory_schema.reservations
  id UUID PK, order_id UUID UNIQUE,                         -- idempotency key
  status VARCHAR(30),                                       -- RESERVED | CONFIRMED | RELEASED | EXPIRED
  expires_at TIMESTAMPTZ, version BIGINT, created_at, updated_at
inventory_schema.reservation_lines
  reservation_id UUID FK, product_id UUID, quantity INT CHECK (quantity > 0), PK (reservation_id, product_id)

order_schema.orders (changed)
  + currency CHAR(3); amount becomes the server-computed total (no longer client input)
order_schema.order_lines (new)
  order_id UUID FK, product_id UUID, sku VARCHAR(64), name VARCHAR(200),
  unit_price NUMERIC(19,4), quantity INT, PK (order_id, product_id)   -- price/name snapshot at order time
```

Order lines **copy** the price and name at order time, so a later catalog change never rewrites a past order and
order-service never reads product data at query time.

### 4.3 APIs (all under `/api/v1`, ProblemDetail errors)

| Service | Endpoint | Auth | Notes |
|---|---|---|---|
| product | `GET /products`, `GET /products/{id}` | public or bearer (D4) | Paged, deterministic sort. Only `ACTIVE` products for non-admins. |
| product | `POST /products`, `PATCH /products/{id}` | `ROLE_ADMIN` | Needs an admin provisioning story (D3). |
| product | `GET /products?ids=...` (batch) | bearer | Used by order-service to price a cart in one call. |
| inventory | `GET /inventory/{productId}` | bearer | Available = `on_hand - reserved`. |
| inventory | `PUT /inventory/{productId}` | `ROLE_ADMIN` | Set or adjust stock. |
| inventory | `POST /inventory/reservations` | service (D2) | Body `{orderId, lines[]}`. Idempotent on `orderId`. `409 INSUFFICIENT_STOCK` lists the short lines. |
| inventory | `POST /inventory/reservations/{orderId}/confirm`, `.../release` | service (D2) | Idempotent; repeating a call is a no-op. |

New error codes: `PRODUCT_NOT_FOUND`, `PRODUCT_NOT_ACTIVE`, `INSUFFICIENT_STOCK`, `RESERVATION_NOT_FOUND`,
`PRODUCT_SERVICE_UNAVAILABLE` and `INVENTORY_SERVICE_UNAVAILABLE` (both `503`). Reservation endpoints are internal
and **shouldn't be routed by the gateway** (D2).

### 4.4 Order creation flow (orchestrated by order-service, synchronous v1)

```mermaid
sequenceDiagram
    participant C as Client
    participant O as order-service
    participant P as product-service
    participant I as inventory-service
    participant Pay as PaymentClient
    C->>O: POST /orders {lines: [{productId, quantity}]}
    O->>P: GET /products?ids=... (prices, status)
    P-->>O: products
    O->>O: tx1: save order PENDING with line snapshots + total
    O->>I: POST /inventory/reservations {orderId, lines}
    alt insufficient stock
        I-->>O: 409 INSUFFICIENT_STOCK
        O->>O: tx: mark REJECTED
        O-->>C: 409 INSUFFICIENT_STOCK
    else reserved
        I-->>O: 201 RESERVED (expires_at)
        O->>Pay: authorize(orderId, total), outside any DB transaction
        alt paid
            O->>I: confirm(orderId)
            O->>O: tx: mark PAID
            O-->>C: 201 PAID
        else declined or payment unavailable
            O->>I: release(orderId)
            O->>O: tx: mark FAILED (saved)
            O-->>C: 502 / 503 ProblemDetail
        end
    end
```

Key properties:

- **Short local transactions, with no remote call inside one.** This replaces today's single transaction that
  wraps the payment call (R1).
- **Every remote step is idempotent on `orderId`,** so retries and repeated requests are safe.
- **Reservations expire** (`expires_at`, for example 15 minutes) and a cleanup job releases them. That covers
  order-service crashing between steps.
- **A reconciliation job** in order-service finds orders stuck in `PENDING` past the reservation TTL and marks them
  `FAILED` (or retries confirm/release). Together with the expiry this makes the flow recover after a crash without
  a message broker.
- **Phase 2 (optional, D1):** move to events with a transactional outbox (order-service writes `OrderPlaced`,
  inventory consumes it). That adds a broker (Kafka or RabbitMQ) to the local stack and observability setup.

### 4.5 Inter-service HTTP client standard (new; applies to all future calls)

- Spring Framework 7 `RestClient` with declarative `@HttpExchange` interfaces (HTTP service clients). Base URLs come
  from env vars with localhost defaults (`PRODUCT_SERVICE_URL`, `INVENTORY_SERVICE_URL`).
- Explicit connect and read timeouts per client. One named Resilience4j instance per dependency (`productClient`,
  `inventoryClient`) with **retry only on transient errors** (I/O errors, 502/503/504, never 4xx) and a circuit
  breaker. Clients live in the `service` package behind an interface, so tests can mock them.
- Propagation: the OTel agent instruments `RestClient` and propagates W3C `traceparent` automatically. Add an
  interceptor that forwards `X-Request-Id` from the MDC (nothing does this today because there were no calls), and the
  caller's or service's bearer token (D2).
- Map client errors in the calling service's `@Order(0)` advice: upstream `4xx` → domain error, `5xx` or timeout →
  `502`, circuit open → `503`.
- Consider putting the interceptor and `RestClient` defaults in `libs/common`, since every servlet service that
  calls another service needs them.

### 4.6 Changes outside the two new modules

| Area | Change |
|---|---|
| Build | `settings.gradle` includes. Each module's `build.gradle` follows order-service (common, JPA, Flyway, aspectj, Resilience4j if it makes calls). |
| Database | `init-databases.sql`: add roles `product_service` and `inventory_service` and their databases, plus `REVOKE CONNECT`. `docker-compose.yml`: `PRODUCT_DB_PASSWORD` and `INVENTORY_DB_PASSWORD` variables for `postgres-init`. |
| Gateway | Routes `Path=/api/v1/products/**` → product-service and `Path=/api/v1/inventory/**` → inventory-service, **excluding** `/api/v1/inventory/reservations/**`. Env vars with localhost defaults. Update the gateway test config. |
| order-service | New `CreateOrderRequest` with `lines`, order lines, a Flyway migration, `ProductClient` and `InventoryClient`, the new flow, and the transaction fix (R1). It's a breaking API change (D5). Assistant tool descriptions mention order fields and may need updating. |
| Security | `app.security.public-paths` for public catalog reads (if D4 allows). Method security or path rules for `ROLE_ADMIN`. A service-to-service authentication mechanism (D2). |
| Observability | Add both `job`s to `ServiceDown`. New meters: `products.lookups{outcome}`, `inventory.reservations{outcome}` (reserved, insufficient, released, expired), `inventory.stock.available` gauge (low cardinality: aggregate or per-SKU only if the catalog is small). New alerts: high `INSUFFICIENT_STOCK` rate, reservation expiry rate, `productClient`/`inventoryClient` circuit open. Extend or add dashboards. |
| Docs and tools | `services/<name>/AGENTS.md` + `CLAUDE.md` stub for each new service. README API table and ports. `http/product-service.http`, `http/inventory-service.http`. |
| Tests | Per service: controller tests (happy path, validation, 401, admin-only 403). Inventory: concurrent reservation test (no oversell), idempotency test. order-service: flow tests with mocked `ProductClient`/`InventoryClient` for every branch in 4.4. |

### 4.7 Suggested phases

1. **Prerequisites:** fix the order transaction design (R1), filter payment retries (R4), raise or override the
   gateway timeout for `/api/v1/chat` (R3). Agree on D1–D6.
2. **Product Service:** catalog CRUD, admin role, gateway route, observability. Order-service unchanged.
3. **Inventory Service:** stock and reservations with expiry, concurrency tests.
4. **Order integration:** order lines, the HTTP client standard (4.5), the flow in 4.4, reconciliation job,
   new `POST /orders` contract (versioned or migrated per D5).
5. **Hardening (optional):** containerize services, Testcontainers, contract tests, CI, outbox/broker if D1 chooses
   it.

## 5. Architectural risks

Severity reflects impact after Product and Inventory are added, not in the current demo.

| ID | Risk | Evidence | Impact | Severity | Recommendation |
|---|---|---|---|---|---|
| R1 | **Resolved 2026-12-12** (`OrderService.create` commits the order before the payment, outside a transaction; reconciliation is still open, R7). Was: the remote payment call runs inside the order's DB transaction; `FAILED` orders aren't saved (rolled back with the exception). | `OrderService.create` is `@Transactional` and calls `paymentClient.authorize`. The helper `@Transactional` methods are self-invoked (no proxy). | A database connection is held for up to ~1s per order across retries. No audit trail of failures. Reserve → release can't work if the failed state disappears. | High | Short transactions per step (separate bean or `TransactionTemplate`). Save `PENDING` before remote calls and `FAILED`/`REJECTED` after. |
| R2 | Order price comes from the client. | `CreateOrderRequest.amount` is client input. | Once a catalog exists, clients could set their own price. | High (with catalog) | Compute the total server-side from Product prices and snapshot them in order lines. |
| R3 | The gateway response timeout (10s) is shorter than the assistant's model call (60s timeout, 2 retries). | `api-gateway` `response-timeout: 10s`. order-service `spring.ai.anthropic.timeout: 60s`, `max-retries: 2`. | Slow `/api/v1/chat` requests return a gateway timeout while order-service keeps working on a reply nobody receives. | Medium (today) | Per-route `response-timeout` metadata for the chat route, or align the timeouts. |
| R4 | Retry and circuit breaker treat business declines as transient failures. | No `retry-exceptions`/`ignore-exceptions`/`record-exceptions` on `paymentClient`. `PaymentException` is used for declines and interruptions alike. | Declines are retried (wrong for a real gateway, and risks double charges without idempotency). Normal decline rates can open the breaker. The same pattern copied to product/inventory clients would retry `409 INSUFFICIENT_STOCK`. | Medium | Separate transient from business exceptions. Retry only transient ones. Pass an idempotency key (`orderId`) to authorize. |
| R5 | No service-to-service authentication model. | The JWT chain only knows end-user tokens. user-service has no client-credentials grant. | Internal reservation endpoints would be callable by any logged-in user, or would trust the network. | High (with internal APIs) | Decide D2 before building inventory reservations. |
| R6 | Oversell under concurrency. | (New) Two orders reserving the last unit concurrently. | Negative stock or double allocation. | High (inventory) | Optimistic locking (`@Version`) or a conditional `UPDATE ... SET reserved = reserved + :q WHERE on_hand - reserved >= :q`, with a concurrency test. |
| R7 | Partial failure between steps leaves inconsistent state. | Synchronous orchestration without a broker. | Stock stays reserved for a dead order, or an order stays `PENDING` forever. | Medium | Reservation TTL with an expiry job, a reconciliation job and idempotent steps (4.4). Outbox later if needed. |
| R8 | Five services, all run by hand with `bootRun`. Static URLs, no images. | No Dockerfile, `bootBuildImage` or Compose entries for services. | Slow onboarding, no production-like environment, and the OTel agent is only attached through `bootRun`. | Medium | Containerize (`bootBuildImage` + agent via `JAVA_TOOL_OPTIONS`) behind a Compose profile. Service discovery isn't needed locally; use DNS names in containers or on Kubernetes. |
| R9 | Tests use H2, not PostgreSQL. | `testRuntimeOnly h2`, `MODE=PostgreSQL`. `V1.002` already needed an H2 workaround. | Locking behaviour (R6), `CHECK` constraints and SQL differences go unverified. | Medium | Testcontainers PostgreSQL for repository and concurrency tests. Keep H2 for fast controller tests if desired. |
| R10 | The ephemeral JWT key fallback can reach a shared environment. | `JwtConfig` generates a key pair when PEMs are unset. | Tokens become invalid on every restart and differ between replicas. Hard to diagnose with more consumers. | Medium | Fail startup when keys are missing outside the `local` profile or environment. |
| R11 | Actuator `health` and `info` are open on the application port. | `permitAll` in `CommonAutoConfiguration`. All other endpoints are switched off and need `ROLE_ADMIN` (`docs/container-security.md`). | Low today. Grows if more endpoints are exposed. | Low | Separate management port when deploying (already noted in code). |
| R12 | Gateway errors aren't in the RFC 9457 format. | The gateway doesn't depend on `libs/common` and has no problem-details configuration. | Clients see two error shapes (for example on gateway timeouts or no-route). | Low | Enable WebFlux problem details or add a small error handler in the gateway. |
| R13 | Configuration and documentation drift. | Docs say Prometheus runs with `--web.enable-otlp-receiver`; Compose uses `--enable-feature=otlp-write-receiver` (correct for v2.54.1). A `macbook` scrape job targets `host.docker.internal:9100`. `OrderStatus.PAYMENT_PENDING` and `Role.ADMIN` are unused. | Misleading guidance for people and agents. Dead states confuse the new order lifecycle. | Low | Correct the docs. Remove or document the host scrape job. Use or remove the unused enum values as part of the new lifecycle. |
| R14 | `ServiceDown` lists `job`s by hand, and some alert ratios don't aggregate across instances. | `alerts.yml`. `HighOrderFailureRate` has no `sum()`. | New services aren't monitored for liveness until someone remembers. Per-instance noise when scaled. | Low | Add new services to `ServiceDown` as part of the definition of done. Aggregate with `sum by (job)`. |
| R15 | Pinned versions without a single source. | OTel agent and annotations pinned separately. Resilience4j and Lombok are also pinned. | Version skew between the agent and annotations. | Low | A Gradle version catalog (`gradle/libs.versions.toml`). |

## 6. Decisions requiring clarification

| ID | Question | Options | Recommendation | Blocks |
|---|---|---|---|---|
| D1 | Synchronous orchestration or event-driven saga for order → inventory? | (a) Synchronous REST + TTL + reconciliation. (b) Outbox + broker (Kafka/RabbitMQ) choreography. | (a) first: no new infrastructure, easy to trace. Revisit (b) if order volume or decoupling needs grow. | Phase 4 |
| D2 | How do services authenticate to each other? | (a) Relay the user's token. (b) Client-credentials service tokens (extend user-service or adopt Spring Authorization Server/Keycloak). (c) Network trust plus gateway exclusion only. | (b) for internal endpoints (`SERVICE` role or scope). (a) is acceptable for read-only product lookups. Avoid (c). | Inventory reservations |
| D3 | Who manages the catalog and stock, and how is an admin created? | Seed an admin through a migration/env, an admin-only registration endpoint, or an external IdP. | A bootstrap admin from configuration (env vars), plus `ROLE_ADMIN` checks with method security. | Product/Inventory write APIs |
| D4 | Is the product catalog public (no token)? | Public reads vs authenticated reads. | Public `GET` for active products via `app.security.public-paths`. Writes admin-only. | Product API, gateway |
| D5 | How is `POST /api/v1/orders` changed from `{amount}` to `{lines[]}`? | Breaking change in `v1` (demo, no external clients), or `/api/v2/orders` side by side. | If there are no external consumers, change `v1` and update `http/`, README and tests together. Otherwise `v2`. | Order integration |
| D6 | How does Inventory learn about products? | (a) Admin creates stock per product id. (b) product-service calls or emits an event on create/discontinue. (c) Inventory validates ids against product-service. | (a) keeps the services independent. Inventory rejects unknown ids only for reservations order-service has already validated. | Inventory API |
| D7 | Repository layout: modules in this monorepo or separate repositories? | Monorepo modules, or separate repos with `libs/common` published as a versioned artifact. | Monorepo modules: they reuse `libs/common`, the `bootRun` agent wiring and the conventions. | Everything |
| D8 | Currency and money rules? | Single currency vs multi-currency, rounding mode, tax out of scope? | Single currency (for example `EUR`) stored explicitly, `BigDecimal` with `HALF_EVEN`, no tax. | Data model |
| D9 | Reservation semantics? | TTL length. Is a confirmed reservation decremented from `on_hand` immediately? Partial fulfilment allowed? Does cancelling a `PAID` order restock? | 15-minute TTL. Confirm moves quantity from reserved to sold (`on_hand -= q`). All-or-nothing reservations. Restock on cancellation of unshipped orders. | Inventory design |
| D10 | Target runtime for five services? | Keep `bootRun` only, Compose profile with images, or Kubernetes. | Compose profile with `bootBuildImage` images next to the observability stack. | Phase 5 |
| D11 | Should the order assistant cover products and stock? | No change, or read-only product/availability tools. | Not in this integration. Add later as read-only tools with the same ownership rules. | Assistant scope |

## 7. Appendix: evidence index

| Topic | Files |
|---|---|
| Build and versions | `settings.gradle`, `build.gradle`, `libs/common/build.gradle`, `services/*/build.gradle`, `gradle/wrapper/gradle-wrapper.properties` |
| Service configuration | `services/*/src/main/resources/application.yaml`, `services/*/src/test/resources/application.yaml` |
| Security | `libs/common/.../CommonAutoConfiguration.java`, `CurrentUser.java`, `services/user-service/.../config/JwtConfig.java`, `service/AuthService.java` |
| Order flow and resilience | `services/order-service/.../service/OrderService.java`, `SimulatedPaymentClient.java`, `api/OrderExceptionHandler.java` |
| Gateway | `services/api-gateway/src/main/resources/application.yaml`, `RequestIdFilter.java` |
| Database provisioning | `deploy/postgres/init-databases.sql`, `docker-compose.yml`, `services/*/src/main/resources/db/migration/` |
| Observability | `deploy/otel/agent.properties`, `deploy/otel/collector.yaml`, `deploy/prometheus/*.yml`, `deploy/loki/loki.yaml`, `deploy/tempo/tempo.yaml`, `deploy/grafana/` |
| Roadmap | `PLAN.md` (SLOs, alert routing, exemplars, Tempo metrics-generator, ...) |
