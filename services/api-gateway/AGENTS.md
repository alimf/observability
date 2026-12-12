# api-gateway (:8080)

Spring Cloud Gateway **server-webflux** (reactive). Package root `org.alim.gateway`.

- **Routing only.** Routes live in `application.yaml` under `spring.cloud.gateway.server.webflux.routes`, by path,
  to `USER_SERVICE_URL` / `ORDER_SERVICE_URL` / `PRODUCT_SERVICE_URL`. Prefer config routes to Java `RouteLocator` beans.
- **No auth at the gateway.** Services enforce authentication and ownership themselves (zero trust between
  services), and the gateway forwards `Authorization` untouched. Don't add token validation, user lookups or
  business rules here. Ask first if a change seems to need it.
- Does **not** depend on `libs/common`: that library is servlet-based (filters, MVC advice). Don't add it. Write
  reactive equivalents here when needed.
- `RequestIdFilter` makes sure every request has `X-Request-Id`: it keeps a well-formed client value, replaces
  anything else, forwards it downstream (where `RequestLoggingFilter` puts it into MDC) and echoes it. Keep the header
  name and the accepted format in sync with `libs/common`.
- `management.metrics.enable` in `application.yaml` is a copy of libs/common's Micrometer allow-list
  (ADR-0009). The gateway exports only `logback.events` through the agent's bridge: the agent already measures HTTP
  per route, so `http.server.requests` and `spring.cloud.gateway.requests` stay off. `MicrometerMetersTest` keeps the
  two lists equal.
- Reactive code only: no blocking calls (`block()`, JDBC, `Thread.sleep`) on request paths.
- A new route to an existing backend: follow the checklist in `.claude/rules/api-design.md`.
- A new backend also needs its `<NAME>_SERVICE_URL` variable with a localhost default (and in `compose.app.yml`), and a
  routing check in `http/api-gateway.http`.

## Tests

- `RequestIdFilterTest`: filters are unit-tested with `MockServerWebExchange`.
- `GatewayApplicationTests`: the context loads.
- `ApplicationConfigurationTest`: host defaults and environment overrides in the main `application.yaml`.
- `HealthProbesTest`: the probe groups. The gateway owns no database, so readiness is `readinessState` only.
- `MicrometerMetersTest`: the allow-list equals `libs/common`'s, and only log events are created.
