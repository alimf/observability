# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A Gradle multi-module microservice sample (API gateway, user service, order service) whose real purpose is to exercise
a local observability stack: vendor-neutral OpenTelemetry (OTLP) traces/metrics/logs through an OTel Collector to
Tempo, Prometheus and Loki, Grafana dashboards, and Alertmanager alerts. Payment is simulated (`SimulatedPaymentClient`:
10% decline rate, 20–150 ms latency) so failures, retries, and
circuit-breaker trips actually happen. See README.md for the architecture diagram and API table.

## Commands

```bash
docker compose up -d                 # Postgres, OTel Collector, Prometheus, Alertmanager, Tempo, Loki, Grafana (services are NOT in compose)
./gradlew :services:user-service:bootRun    # :8081 (needs Postgres from compose)
./gradlew :services:order-service:bootRun   # :8082 (needs Postgres; fetches JWKS from user-service lazily)
./gradlew :services:api-gateway:bootRun     # :8080
./gradlew build                      # compile + test everything
./gradlew test                       # all tests; uses in-memory H2, no compose services needed
./gradlew :services:order-service:test --tests 'org.alim.order.service.OrderServiceTest'
./gradlew :services:order-service:test --tests 'org.alim.order.service.OrderServiceTest.someMethod'
```

There is no linter/formatter configured.

Toolchain is JDK 27 and `options.release = 27` (set once in the root `build.gradle`). Stack: Spring Boot 4.2 (Spring
Framework 7.1, Jackson 3 — `tools.jackson.*`, annotations stay `com.fasterxml.jackson.annotation`), Spring Cloud
2026.0 (Gateway 5.1, routes under `spring.cloud.gateway.server.webflux.*`), Spring AI 2.1 BOM imported (add
`org.springframework.ai:*` starters without versions). Boot 4 is modular: Flyway needs `spring-boot-starter-flyway`
(plain `flyway-core` is not auto-configured), AOP is `spring-boot-starter-aspectj`, MockMvc tests need
`spring-boot-starter-webmvc-test`, Resilience4j is `resilience4j-spring-boot4` (version pinned; not in its BOM).
Lombok is pinned in the root `build.gradle`; JDK 27 needs Lombok ≥ 1.18.48.

## Architecture

Modules (root `build.gradle` applies the shared Java/Lombok/test config; `services/*` get the Boot plugin, `libs/*` are
`java-library`). Package roots: `org.alim.common`, `org.alim.user`, `org.alim.order`, `org.alim.gateway`.

- `libs/common` — auto-configured (`META-INF/spring/...AutoConfiguration.imports` → `CommonAutoConfiguration`) for every
  servlet service: `RequestLoggingFilter` (sets `requestId` in MDC from/to `X-Request-Id`, one ECS log line per request,
  skips `/actuator/**`), an `OpenTelemetry` bean (`GlobalOpenTelemetry`, the agent's SDK at runtime, no-op in tests),
  `GlobalExceptionHandler` (lowest-precedence advice; RFC 9457 `ProblemDetail` with `code` and
  `timestamp`, validation adds `errors`), and a default stateless JWT resource-server `SecurityFilterChain`
  (`/actuator/**` open; extra open paths via `app.security.public-paths`, entries are `"<pattern>"` or
  `"<METHOD> <pattern>"`; authorities from the `roles` claim). Defining your own `SecurityFilterChain` opts out.
  Service-specific advices must be `@Order(0)` so they beat the common catch-all `Exception` handler, and must not
  extend `ResponseEntityExceptionHandler` (the common one does). `CurrentUser.id(jwt)` is how services get the acting
  user (token `sub`, a UUID).
- `services/user-service` (:8081) — `User` entity (`users` table, bcrypt via delegating encoder), `POST /api/v1/users`
  (register), `POST /api/v1/auth/login` (RS256 token, OAuth-style `access_token/token_type/expires_in` body),
  `GET /api/v1/users/me`, `GET /.well-known/jwks.json`. `JwtConfig` loads `app.jwt.private-key/public-key` PEMs or
  generates an ephemeral pair (dev only); it also defines the `JwtDecoder` for its own `/me`. Login runs a dummy bcrypt
  check for unknown emails (timing) and returns the same `INVALID_CREDENTIALS` either way. Metrics (OTel API):
  `users.registered`,
  `users.logins{outcome}`.
- `services/order-service` (:8082) — `OrderController` (`/api/v1/orders`: POST create, GET list (paged, newest first),
  GET by id, PATCH `{status: CANCELLED}`). The customer is always the token subject (`CreateOrderRequest` has no
  customer field); lookups use `findByIdAndCustomerId`, so foreign orders are `404`. `OrderService.create` saves the
  order as `CREATED` → `PaymentClient.authorize` → `PAID`/`FAILED`, recording metrics and timing around the payment
  call. `SimulatedPaymentClient` is `@Retry` + `@CircuitBreaker` named `paymentClient`
  (`resilience4j.*.instances.paymentClient`) and `@WithSpan` (one `payment authorize` span per retry attempt).
  `OrderMetrics` (OTel metrics API): `orders.created`, `orders.creation.failures`, `orders.payment.success`,
  `orders.creation.duration` (s histogram) and a `resilience4j.circuitbreaker.state{name,state}` gauge read from the
  `CircuitBreakerRegistry`.
  Validates tokens against `USER_SERVICE_JWKS_URI` (`jwk-set-uri`) plus `issuer-uri`/`audiences` as claim checks (no
  OIDC discovery). Deliberately has no Data REST dependency: it would auto-export repositories and bypass ownership.
  `POST /api/v1/chat` (`ChatController` → `assistant.OrderAssistant`): Spring AI `ChatClient` on Anthropic
  (`app.assistant.model/max-tokens/effort`, key from `ANTHROPIC_API_KEY`). Tools are `OrderAssistantTools`, built per
  request and bound to the token subject (read-only, same ownership rule). Don't set temperature/top-p/top-k or disabled
  thinking: current Claude models reject them (400). Refusals (`FILTERED`) get a fixed reply; SDK errors → 503
  `ASSISTANT_UNAVAILABLE`. Tests mock `OrderAssistant` / `ChatModel`; never call the real API. The gateway routes
  `/api/v1/chat` to order-service.
  Memory: `ConversationStore` on the Spring AI **Session API** (JDBC; `AI_SESSION*` tables from Flyway `V1.002`,
  Spring AI's schema init is off; `ChatMemory`/`MessageChatMemoryAdvisor` are deprecated in 2.1). The session's
  `principalName` is the customer id (foreign/expired → 404). Only plain user/assistant text is stored and replayed,
  append-only: never replay thinking blocks, trim old turns or edit the system prompt/tools mid-conversation — Claude
  binds thinking blocks to the exact prior conversation (possible 400). Long conversations hit `max-turns` (409)
  instead of being trimmed. In that migration `timestamp` is unquoted so it matches the H2 dialect in tests.
- `services/api-gateway` (:8080) — Spring Cloud Gateway server-webflux (does NOT depend on `libs/common`). Static routes by
  path to user/order service (`USER_SERVICE_URL`, `ORDER_SERVICE_URL`), `RequestIdFilter` ensures `X-Request-Id`. No
  auth at the gateway; services enforce it themselves.

Note: `OrderService`'s package-private `@Transactional` helpers (`createPendingOrder`, `markPaid`, `markFailed`) are
self-invoked, so their annotations have no proxy effect — everything runs in `create()`'s single transaction, which is
rolled back when the payment exception is rethrown (so `FAILED` orders are never actually persisted).

### Cross-cutting coupling to keep in sync

- **JWT contract**: `JWT_ISSUER` and `JWT_AUDIENCE` must be identical in user-service (`app.jwt.*`) and every resource
  server (`spring.security.oauth2.resourceserver.jwt.issuer-uri/audiences`), and tokens carry roles in the `roles` claim
  that `libs/common` maps to `ROLE_*`.
- **Metric names** are referenced in Prometheus form (OTLP translation: dots → underscores, counters `_total`, unit
  `s` → `_seconds`) by
  `deploy/prometheus/alerts.yml` and `deploy/grafana/dashboards/orders-dashboard.json`. Renaming a meter or the
  `paymentClient` Resilience4j instance breaks alerts/dashboards. Alerts also depend on the Prometheus `job` label,
  which is the OTel `service.name` (= Gradle project name via `OTEL_SERVICE_NAME` in `bootRun`): `api-gateway`,
  `user-service`, `order-service`. `ServiceDown` uses `absent_over_time(target_info{job=...})` because pushed
  metrics have no `up` series.
- **Schema**: each service owns its own database and Flyway migrations (`src/main/resources/db/migration`, naming
  `V1.001__...sql`) in `user_schema` / `order_schema` inside `user_db` / `order_db`. Databases and login roles are
  created by `deploy/postgres/init-databases.sql`, run by the one-shot `postgres-init` Compose service on every `up`
  (idempotent: creates missing roles/databases, resets role passwords from `USER_DB_PASSWORD`/`ORDER_DB_PASSWORD`,
  defaults = role names = the services' `DB_PASSWORD` defaults). It is not in `docker-entrypoint-initdb.d`, so it
  also works on volumes created before it existed; keep it idempotent.
  Hibernate runs with `ddl-auto: validate`, so entity changes need a matching new migration.
- **Tests**: each service's `src/test/resources/application.yaml` *shadows* (does not merge with) its main
  `application.yaml`, because they share a file name. It sets H2 in PostgreSQL mode and `ddl-auto: create-drop`,
  and anything else the test context needs (e.g. order-service's `jwk-set-uri`). Order controller tests mock
  `PaymentClient` with `@MockitoBean` because the real one fails 10% of calls at random.

## Local stack wiring

Telemetry is vendor-neutral OpenTelemetry end to end. Code uses only the OTel **API** (`libs/common` exposes it; no
Micrometer registry, tracing bridge or exporter dependencies). The **SDK** is the OpenTelemetry Java agent, resolved by
the `otelAgent` Gradle configuration in the root `build.gradle` and attached by each service's `bootRun` together with
`deploy/otel/agent.properties` (OTLP http/protobuf to `http://localhost:4318` for traces, metrics, logs; standard
`OTEL_*` env vars override, e.g. `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_TRACES_SAMPLER=parentbased_traceidratio` +
`OTEL_TRACES_SAMPLER_ARG`). HTTP server/client, JDBC, Hikari, JVM and Logback instrumentation all come from the agent;
tests and plain `java -jar` runs have no agent, so the API is a no-op there.

The OTel Collector (`deploy/otel/collector.yaml`) is the only thing that knows the backends: traces → Tempo (OTLP),
metrics → Prometheus' OTLP receiver (`--web.enable-otlp-receiver`, no scrape jobs for the services), logs → Loki's
`/otlp` endpoint. To change a backend, edit a collector exporter. Grafana (:3000, anonymous viewer) is provisioned
from `deploy/grafana/provisioning` (Loki `trace_id` derived field → Tempo; Tempo span → Loki logs). Alertmanager's
receiver is intentionally empty. Logs are also ECS JSON on the console (Spring Boot's `StructuredLogEncoder`); the
agent's Logback appender sends the same records over OTLP with `trace_id`/`span_id` and the MDC `requestId` attribute.

Loki: indexed labels come from OTLP resource attributes (`service_name`, `deployment_environment_name`, ...);
`trace_id`/`span_id`/`requestId` are structured metadata, so query them as
`{service_name="order-service"} | trace_id="..."`, never as stream selectors. Loki's image is distroless (no Compose
healthcheck; use `curl localhost:3100/ready`; collector readiness is `localhost:13133`). Tempo needs the `tempo-init`
service to chown its volume (Tempo runs as UID 10001).
