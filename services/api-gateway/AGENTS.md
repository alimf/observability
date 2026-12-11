# api-gateway (:8080)

Spring Cloud Gateway **server-webflux** (reactive). Package root `org.alim.gateway`.

- **Routing only.** Routes live in `application.yaml` under `spring.cloud.gateway.server.webflux.routes`, by path,
  to `USER_SERVICE_URL` / `ORDER_SERVICE_URL` / `PRODUCT_SERVICE_URL`. Prefer config routes to Java `RouteLocator` beans.
- **No auth at the gateway.** Services enforce authentication and ownership themselves (zero trust between
  services), and the gateway forwards `Authorization` untouched. Don't add token validation, user lookups or
  business rules here. Ask first if a change seems to need it.
- Does **not** depend on `libs/common`: that library is servlet-based (filters, MVC advice). Don't add it. Write
  reactive equivalents here when needed.
- `RequestIdFilter` makes sure every request has `X-Request-Id` and forwards it downstream, where
  `RequestLoggingFilter` puts it into MDC. Keep the header name in sync with `libs/common`.
- `management.metrics.enable` in `application.yaml` is a copy of libs/common's Micrometer allow-list
  (ADR-0009). The gateway exports only `logback.events` through the agent's bridge: the agent already measures HTTP
  per route, so `http.server.requests` and `spring.cloud.gateway.requests` stay off. `MicrometerMetersTest` keeps the
  two lists equal.
- Reactive code only: no blocking calls (`block()`, JDBC, `Thread.sleep`) on request paths.
- A new backend route also needs the service URL env var with a localhost default, a request in
  `http/api-gateway.http`, and a README row.
- Tests: filters are unit-tested with `MockServerWebExchange` (`RequestIdFilterTest`). `GatewayApplicationTests` checks
  that the context loads.
