# product-service (:8083)

Catalogue & Pricing bounded context: products, SKUs, categories and prices (ADR-0002). Package root
`org.alim.product`; database `product_db` / schema `product_schema` / role `product_service` (ADR-0003).

**Status**

- `catalogue` is complete: domain model (`catalogue.domain`, `shared.domain`), PostgreSQL persistence
  (`catalogue.infrastructure`, Flyway `V1.001`), use cases (`catalogue.application.ProductService`) and the REST API
  `/api/v1/products` (`catalogue.api`), routed by the gateway and documented with OpenAPI.
- `category` and `pricing` are empty packages. Contracts to build against: `docs/architecture/service-boundaries.md`
  §4.1 (data), §5 (aggregates), §7.2 (API).

## Package-by-feature DDD layout

This service is organized **by feature first, then by layer**. It deliberately differs from the layer-first layout
of user- and order-service, and this file overrides `.claude/rules/java-code-style.md` for this module.

```text
org.alim.product
├── ProductServiceApplication
├── catalogue/        products                (aggregate Product: ProductId, Sku, Money price, ProductStatus)
│   ├── domain/       aggregates, value objects, domain exceptions, repository interfaces (ports)
│   ├── application/  use cases: @Service, @Transactional, commands/queries, result records
│   ├── api/          @RestController, request/response records, @Order(0) exception advice
│   └── infrastructure/ Spring Data adapters implementing domain ports, outbound clients, feature config
├── category/         category tree            (aggregate Category), same four layers
├── pricing/          price history and scheduled prices (later), same four layers
├── shared/domain/    shared kernel: Sku, Money, DomainException
└── config/           service-wide Spring config: method security, OpenAPI document
```

Each package has a `package-info.java` stating its rules. Keep them accurate.

### Dependency rules

| From | May depend on | Must not depend on |
|---|---|---|
| `<feature>.domain` | JDK, `shared.domain`, own feature's `domain` | **Everything else:** Spring, JPA/Hibernate, Jackson, servlet/HTTP, Lombok, `application`, `api`, `infrastructure`, other features. Enforced by `DomainIndependenceTest`. |
| `<feature>.application` | own `domain`, other features' `application` services, `org.alim.common` | any `api`, any `infrastructure`, other features' `domain` |
| `<feature>.api` | own `application`, `org.alim.common`; domain **exceptions** in the exception advice only | `domain` entities or enums in requests/responses, repositories, `infrastructure` |
| `<feature>.infrastructure` | own `domain` and `application`, Spring Data, Spring | `api` |
| `shared.domain` | JDK only | everything in this service |

- **Features talk through application services only.** For example, `pricing.application` asks
  `catalogue.application` whether a SKU exists. It never uses the catalogue repository or entities.
- **No cycles between features:** `pricing` → `catalogue` is allowed, `catalogue` → `pricing` isn't. Compose a combined
  view (a product with its current price) in the API or query layer of the feature that owns the endpoint.
- **Repositories are ports.** `domain` declares `ProductRepository` with domain types only. Its implementation in
  `infrastructure`:
  - maps between the aggregate and a separate persistence model (a JPA entity or JDBC rows)
  - rebuilds aggregates with `Product.restore(...)`
  - enforces SKU uniqueness (`DuplicateSkuException`) and uses optimistic locking
- Domain classes carry **no** JPA annotations.
- **Domain exceptions** extend `shared.domain.DomainException` and carry a stable `code()`. The API layer maps them to
  ProblemDetails (see "Errors" below).
- **Aggregates reference other aggregates by id** (a `Product` holds `categoryIds`, never `Category` objects),
  never by object reference across aggregates.
- **Transactions:** one aggregate per transaction in `application` services (`@Transactional(readOnly = true)` at the
  class level, `@Transactional` on commands).
- **API responses** are records built from application results, never entities. The application layer has its own
  status enum (`ProductState`) so the API never exposes domain types.

`DomainIndependenceTest` enforces the `domain` row; review and the `package-info.java` docs enforce the rest. An
ArchUnit test could automate that, but it's a new dependency and needs approval first.

## Conventions carried over from the rest of the system

- Security: the default JWT resource-server chain from `libs/common`.
  - Every path is authenticated except Actuator health and info, `GET /api/v1/products[/*]` and the OpenAPI docs.
  - Add a public read to `app.security.public-paths` **together with** the endpoint that serves it.
  - Admin endpoints need `ROLE_ADMIN`.
  - Internal endpoints (`/internal/v1/...`, ADR-0008, *Proposed*) need the service-token mechanism, which doesn't
    exist yet. Don't add internal endpoints before it does.
- Errors: `ProblemDetails.of(status, CODE, detail)` with codes prefixed by the resource (`PRODUCT_NOT_FOUND`,
  `SKU_ALREADY_EXISTS`, ...). Advice classes are `@Order(0)` and don't extend `ResponseEntityExceptionHandler`.
- Persistence: Flyway migrations in `src/main/resources/db/migration`, `ddl-auto: validate`. Money is `NUMERIC(19,4)` +
  `VARCHAR(3)` currency. SKU codes are immutable (ADR-0005, *Proposed*).
- Metrics: none yet. Where needed, one `observability`-style metrics component per feature, meter names `products.*`,
  `prices.*`. Add alerts and dashboard panels in `deploy/` in the same change.
- Configuration: the documented variables (README, `.env.example`) are `DB_HOST`, `DB_PORT`, `PRODUCT_DB_PASSWORD` (or
  per process `DB_USERNAME`/`DB_PASSWORD`), `PRODUCT_SERVICE_HTTP_PORT`,
  `USER_SERVICE_HTTP_PORT`/`USER_SERVICE_JWKS_URI`, `JWT_ISSUER`, `JWT_AUDIENCE` and `APP_ENVIRONMENT`. Spring's relaxed
  binding can override anything else (e.g. `SERVER_PORT`, `SPRING_DATASOURCE_URL`).
- This service calls **no other service** except fetching the JWKS (ADR-0004). It never reads Inventory or Order data.

## Catalogue API (`catalogue.api`, `catalogue.application`)

| Method | Path | Who | Result |
|---|---|---|---|
| `GET` | `/api/v1/products?status=&page=&size=` | public | Sellable (`ACTIVE`) products by name, then id. Admins get all and may filter by `status`. |
| `GET` | `/api/v1/products/{productId}` | public | A sellable product; admins see any. Others get `404 PRODUCT_NOT_FOUND`, so drafts don't leak. |
| `POST` | `/api/v1/products` | `ROLE_ADMIN` | Create a `DRAFT` (`sku`, `name`, `description?`, `price?`). `201` + `Location`. |
| `PATCH` | `/api/v1/products/{productId}` | `ROLE_ADMIN` | Change `name`/`description`/`price`, then move to target `status` `ACTIVE`/`INACTIVE`/`ARCHIVED`. |

- **Lifecycle as a target state** (api-design rule): `PATCH {"status": ...}` calls `Product.changeStatus`, which
  goes through `activate()`/`deactivate()`/`archive()`, so one place holds the rules.
- **PATCH order:** attribute changes are applied first (a draft can get its price and be activated in one request).
  It is one transaction: a rejected status change rolls the attribute changes back too. An empty description (`""`)
  removes it; an empty PATCH is a no-op.
- **Authorization:**
  - Public reads are in `app.security.public-paths` (main **and** test `application.yaml`).
  - Writes use `@PreAuthorize("hasRole('ADMIN')")` (`config.MethodSecurityConfiguration`).
  - Bean Validation of the body runs before the role check: a non-admin gets `400` for a malformed body, `403` for a
    valid one.
  - Admins read through the public endpoints with their token; the controller picks the management or the catalogue
    use case by role.
- **Errors** (`ProductExceptionHandler`, scoped to `catalogue.api`). Keep request validation to shape; business rules
  stay in the domain.

  | Status | Codes | Meaning |
  |---|---|---|
  | `400` | `VALIDATION_ERROR` | Malformed request (Bean Validation: presence, sizes, price shape). Carries `errors[{field, message}]` |
  | `404` | `PRODUCT_NOT_FOUND` | Unknown, or not visible to the caller |
  | `409` | `PRODUCT_STATE_CONFLICT`, `SKU_ALREADY_EXISTS`, `CONCURRENT_MODIFICATION` | Conflict |
  | `422` | `INVALID_SKU`, `INVALID_PRODUCT`, `INVALID_PRODUCT_PRICE`, `INVALID_MONEY` | Well-formed, but a domain rule rejects it. Carries `errors[{field, message}]` |

- **Money in JSON:** `price: {amount, currency}`, amount a JSON number with the currency's decimal places
  (`19.90` EUR, `1500` JPY), never the storage scale.
- **OpenAPI:** springdoc (`springdoc-openapi-starter-webmvc-ui`, pinned in `build.gradle`; 3.2.x targets Boot 4.2).
  - `/v3/api-docs` and `/swagger-ui.html` are public. Disable them with `SPRINGDOC_API_DOCS_ENABLED=false` and
    `SPRINGDOC_SWAGGER_UI_ENABLED=false`.
  - Describe operations with `@Operation`/`@ApiResponse` (meaning of each status and its codes).
  - `OpenApiConfiguration` gives every non-2xx response the shared `Problem` schema and defines the `bearer-jwt` scheme
    used by admin operations.

## Persistence (`catalogue.infrastructure`)

- `ProductEntity`: the JPA persistence model (table `products`), mapped explicitly to and from the aggregate.
  `ProductJpaRepository`: Spring Data, internal. `JpaProductRepository`: the adapter that implements the domain
  port.
- **The repository requires a transaction** (`Propagation.MANDATORY`). Load and save a product in the same one: `save`
  writes through the entity loaded there, so the `@Version` check compares against what the caller read.
- A concurrent change throws Spring's `ObjectOptimisticLockingFailureException`, which the API maps to
  `409 CONCURRENT_MODIFICATION`.
- `save` flushes immediately, so the unique constraint `uq_products_sku` turns into `DuplicateSkuException` right
  there. SKUs are unique forever, archived products included.
- Schema rules (`V1.001`):
  - Prices are `NUMERIC(19,4)` (never floating point) and > 0; amount and currency together or neither.
  - `ACTIVE`/`INACTIVE` require a price. Status and SKU format have checks.
  - `created_at`/`updated_at` are `TIMESTAMP WITH TIME ZONE`, set by the entity in UTC
    (`hibernate.jdbc.time_zone: UTC`).
  - Indexes: `(status, name, id)` for browsing, `(status, created_at DESC, id)` for newest-first admin lists.
- Name search (`q`) will need a trigram index (`pg_trgm`) when it's built. That is Postgres-only, so guard it.
- Migrations must also run on H2 (the fast tests). The test datasource uses `MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE`
  so identifiers fold to lowercase as on PostgreSQL. Both suites run Flyway, and Hibernate only validates the schema
  (`ddl-auto: validate`).

## Tests

- `ProductServiceApplicationTests`: the context loads.
- Domain unit tests (no Spring context): `SkuTest`, `MoneyTest`, `ProductIdTest`, `ProductStatusTest` (the full
  transition matrix), `ProductTest` (attribute, price, lifecycle, `changeStatus`, archived read-only, restore, identity).
- `DomainIndependenceTest`: domain packages import only the JDK and domain code.
- `JpaProductRepositoryIntegrationTest` (PostgreSQL 16 via Testcontainers, `PostgresIntegrationTest` base, server
  time zone deliberately non-UTC): round trips, exact prices, versioning, paging order and status filter, concurrent
  updates, duplicate and reused SKUs, UTC timestamps, every check constraint, and the indexes. Skipped when Docker
  isn't running.
- `ProductServiceTest`: the use cases without Spring, against `InMemoryProductRepository` (a test double of the port).
- `ProductControllerTest`: the HTTP contract on H2: every status and `code`, JSON shape, public vs admin access,
  lifecycle, paging. Tokens go through the application's real `roles` → `ROLE_*` converter (spring-security-test's
  `jwt()` alone only maps `scope`).
- `OpenApiDocumentationTest`: the document is public, lists the operations, secures admin ones, uses `Problem`.
- `ApplicationConfigurationTest`: host defaults and environment overrides in the main `application.yaml`.
- `HealthProbesTest`: the probe groups from the main `application.yaml`; a failing database check makes readiness 503
  while liveness stays 200.
- `StartupTest`: health and probes are open; non-public API paths require a token (`401 UNAUTHENTICATED`); unknown
  paths give a ProblemDetail `404`; `X-Request-Id` is echoed; Flyway owns `product_schema`.
- The test `application.yaml` shadows the main one. It uses H2 in PostgreSQL mode, with the same Flyway schema
  settings as production.
