# product-service (:8083)

Catalogue & Pricing bounded context: products, SKUs, categories and prices (ADR-0002). Package root
`org.alim.product`; database `product_db` / schema `product_schema` / role `product_service` (ADR-0003).

**Status:** the catalogue domain model (`catalogue.domain`, `shared.domain`) and its PostgreSQL persistence
(`catalogue.infrastructure`, Flyway `V1.001`) are implemented and tested. There are no application services or REST
endpoints yet, and the gateway doesn't route to it yet. Contracts to build against:
`docs/architecture/service-boundaries.md` §4.1 (data), §5 (aggregates), §7.2 (API).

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
└── shared/domain/    shared kernel: Sku, Money, DomainException
```

Each package has a `package-info.java` stating its rules. Keep them accurate.

### Dependency rules

| From | May depend on | Must not depend on |
|---|---|---|
| `<feature>.domain` | JDK, `shared.domain`, own feature's `domain` | **Everything else:** Spring, JPA/Hibernate, Jackson, servlet/HTTP, Lombok, `application`, `api`, `infrastructure`, other features. Enforced by `DomainIndependenceTest`. |
| `<feature>.application` | own `domain`, other features' `application` services, `org.alim.common` | any `api`, any `infrastructure`, other features' `domain` |
| `<feature>.api` | own `application`, `org.alim.common` | `domain` entities in responses, repositories, `infrastructure` |
| `<feature>.infrastructure` | own `domain` and `application`, Spring Data, Spring | `api` |
| `shared.domain` | JDK only | everything in this service |

- **Features talk through application services only.** For example, `pricing.application` asks
  `catalogue.application` whether a SKU exists. It never uses the catalogue repository or entities. There are no
  cycles between features: `pricing` → `catalogue` is allowed, `catalogue` → `pricing` isn't. Compose a combined
  view (a product with its current price) in the API or query layer of the feature that owns the endpoint.
- **Repositories are ports.** `domain` declares `ProductRepository` with domain types only. Its implementation in
  `infrastructure` maps between the aggregate and a separate persistence model (a JPA entity or JDBC rows). It
  rebuilds aggregates with `Product.restore(...)`, enforces SKU uniqueness (`DuplicateSkuException`) and uses
  optimistic locking. Domain classes carry **no** JPA annotations.
- **Domain exceptions** extend `shared.domain.DomainException` and carry a stable `code()`: `INVALID_SKU`,
  `INVALID_MONEY`, `INVALID_PRODUCT` (+ `field()`), `INVALID_PRODUCT_PRICE`, `PRODUCT_STATE_CONFLICT`,
  `PRODUCT_NOT_FOUND`, `SKU_ALREADY_EXISTS`. The API layer maps them to ProblemDetails: `400`/`422` for invalid
  input, `404`, and `409`.
- **Aggregates reference other aggregates by id** (a `Product` holds `categoryIds`, never `Category` objects),
  never by object reference across aggregates.
- **Transactions:** one aggregate per transaction in `application` services (`@Transactional(readOnly = true)` at the
  class level, `@Transactional` on commands).
- **API responses** are records built from application results, never entities.

These rules are enforced by review and the `package-info.java` docs. An ArchUnit test would enforce them
automatically, but it's a new dependency and needs approval first.

## Conventions carried over from the rest of the system

- Security: the default JWT resource-server chain from `libs/common`. Every path is authenticated except
  `/actuator/**`. Public catalogue reads are added to `app.security.public-paths` **together with** the endpoints
  that serve them. Admin endpoints need `ROLE_ADMIN`. Internal endpoints (`/internal/v1/...`, ADR-0008) need the
  service-token mechanism, which doesn't exist yet. Don't add internal endpoints before it does.
- Errors: `ProblemDetails.of(status, CODE, detail)` with codes prefixed by the resource (`PRODUCT_NOT_FOUND`,
  `SKU_ALREADY_EXISTS`, `UNKNOWN_SKU`, ...). Advice classes are `@Order(0)` and don't extend
  `ResponseEntityExceptionHandler`.
- Persistence: Flyway migrations in `src/main/resources/db/migration`, starting at `V1.001__...sql`.
  `ddl-auto: validate`. Money is `NUMERIC(19,4)` + `CHAR(3)` currency. SKU codes are immutable (ADR-0005).
- Metrics: one `observability`-style metrics component per feature where needed, meter names `products.*`,
  `prices.*`. Add alerts and dashboard panels in `deploy/` in the same change.
- Configuration is externalized: everything in `application.yaml` can be overridden by environment variables (Spring
  relaxed binding, for example `SERVER_PORT`, `SPRING_DATASOURCE_URL`). The documented variables are `DB_USERNAME`,
  `DB_PASSWORD`, `USER_SERVICE_JWKS_URI`, `JWT_ISSUER`, `JWT_AUDIENCE` and `APP_ENVIRONMENT`.
- This service calls **no other service** except fetching the JWKS (ADR-0004). It never reads Inventory or Order data.

## Persistence (`catalogue.infrastructure`)

- `ProductEntity`: the JPA persistence model (table `products`), mapped explicitly to and from the aggregate.
  `ProductJpaRepository`: Spring Data, internal. `JpaProductRepository`: the adapter that implements the domain
  port.
- **The repository requires a transaction** (`Propagation.MANDATORY`). Load and save a product in the same
  transaction. `save` writes through the entity loaded in that transaction, so the `version` check
  (`@Version`, optimistic locking) compares against what the caller read. A concurrent change throws Spring's
  `ObjectOptimisticLockingFailureException`. Map it to `409 CONCURRENT_MODIFICATION` in the API, as order-service does.
- `save` flushes immediately, so the unique constraint `uq_products_sku` turns into `DuplicateSkuException` right
  there. SKUs are unique forever, archived products included.
- Schema rules (`V1.001`): `NUMERIC(19,4)` prices (never floating point), price amount and currency together or
  neither, price > 0, `ACTIVE`/`INACTIVE` require a price, status and SKU format checks. `TIMESTAMP WITH TIME ZONE`
  for `created_at`/`updated_at`, set by the entity in UTC (`hibernate.jdbc.time_zone: UTC`). Indexes:
  `(status, name, id)` for browsing and `(status, created_at DESC, id)` for newest-first admin lists. Name search
  (`q`) will need a trigram index (`pg_trgm`) when it's built; that would be Postgres-only, so guard it.
- Migrations must also run on H2 (the fast tests). The test datasource uses `MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE`
  so identifiers fold to lowercase as on PostgreSQL. Both suites run Flyway, and Hibernate only validates the schema
  (`ddl-auto: validate`).

## Tests

- `ProductServiceApplicationTests`: the context loads.
- Domain unit tests (no Spring context): `SkuTest`, `MoneyTest`, `ProductIdTest`, `ProductStatusTest` (the full
  transition matrix), `ProductTest` (attribute, price, lifecycle, archived read-only, restore, identity).
- `DomainIndependenceTest`: domain packages import only the JDK and domain code.
- `JpaProductRepositoryIntegrationTest` (PostgreSQL 16 via Testcontainers, `PostgresIntegrationTest` base, server
  time zone deliberately non-UTC): round trips, exact prices, versioning, a concurrent update rejected, duplicate and
  reused SKUs rejected, UTC timestamps, every check constraint, and the indexes. Skipped when Docker isn't running.
- `StartupTest`: health and probes are open; the API requires a token (`401 UNAUTHENTICATED`); unknown paths give a
  ProblemDetail `404`; `X-Request-Id` is echoed; Flyway owns `product_schema`.
- The test `application.yaml` shadows the main one. It uses H2 in PostgreSQL mode, with the same Flyway schema
  settings as production.
