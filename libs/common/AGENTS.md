# libs/common

Shared, auto-configured platform code for every **servlet** service (`CommonAutoConfiguration`, registered in
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`). Package root
`org.alim.common`. Every service depends on it, so treat every public type, bean and default as a published API.

## What it provides

- `RequestLoggingFilter`: `requestId` in MDC from/to `X-Request-Id`, one ECS log line per request, skips
  `/actuator/**`.
- An `OpenTelemetry` bean (`GlobalOpenTelemetry`: the agent's SDK at runtime, no-op in tests).
- `GlobalExceptionHandler`: lowest-precedence advice that extends `ResponseEntityExceptionHandler`, produces RFC 9457
  `ProblemDetail` with `code` + `timestamp`, and adds `errors` for validation. `ProblemDetails.of(..)` is the only way
  services build error bodies.
- A default stateless JWT resource-server `SecurityFilterChain`: `/actuator/health/**` and
  `/actuator/info` open, any other `/actuator/**` `ROLE_ADMIN` only, plus
  `app.security.public-paths` (`"<pattern>"` or `"<METHOD> <pattern>"`), authorities from the `roles` claim →
  `ROLE_*`, and 401/403 as ProblemDetail. A service that defines its own `SecurityFilterChain` opts out.
- `CurrentUser.id(jwt)`: the acting user's UUID (token `sub`). A malformed subject is a 401.
- `MicrometerMeterDefaults` (`EnvironmentPostProcessor`, registered in `META-INF/spring.factories`): adds
  `observability/micrometer-meters.properties` at the lowest precedence. That file holds:
  - the allow-list of Micrometer meters the agent's bridge may export (`management.metrics.enable.all=false` plus
    named meters; ADR-0009)
  - their histogram buckets (`management.metrics.distribution.slo.*`)
  - `server.tomcat.mbeanregistry.enabled=true`, which the Tomcat thread and connection meters need

  Keep its `management.metrics.*` entries equal to the gateway's `application.yaml` (the gateway's
  `MicrometerMetersTest` checks).

## Rules for changing it

- Only add code here that **every** servlet service needs. Domain types, DTOs, clients and anything that only one or
  two services need stay in those services. No "utils" grab-bag.
- New beans are overridable: `@ConditionalOnMissingBean` (or the equivalent) so a service can replace them, as
  the existing ones mostly are.
- Behaviour changes affect all services. Keep defaults backward compatible, and run the whole build (`./gradlew build`),
  not just this module.
- Services' own advices must be `@Order(0)` and must not extend `ResponseEntityExceptionHandler` (this one does).
  Keep that contract if you touch exception handling.
- Dependencies: `api`-scoped only when services need the types (OTel API, Spring Security). No Micrometer, OTel SDK
  or exporters.
- Not used by the gateway (reactive), so don't add WebFlux variants here.
