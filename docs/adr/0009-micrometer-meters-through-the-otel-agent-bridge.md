# ADR-0009: Micrometer meters exported through the OpenTelemetry agent's bridge, allow-listed

- Status: Accepted
- Date: 2026-12-11
- Related: [`instrumentation-strategy.md`](../instrumentation-strategy.md) §4, §6, §10;
  `.claude/rules/observability.md`

## Context

OpenTelemetry is the only telemetry framework: the Java agent is the SDK and the only exporter, and code uses the
OTel API. Spring Boot, Resilience4j, Hikari and Logback already record Micrometer meters in every service. Some of
them fill gaps the agent doesn't measure (payment retries and rejected calls, connection-pool timeouts, log events by
level). Those meters sat in an in-memory registry nobody read. Exporting all of them would duplicate the agent's
HTTP, JVM and pool metrics, and Resilience4j's state gauge would collide with our custom
`resilience4j_circuitbreaker_state` (same name and labels).

## Decision

- We will export Micrometer meters **only through the OpenTelemetry agent's Micrometer bridge**
  (`otel.instrumentation.micrometer.enabled=true` in `deploy/otel/agent.properties`). The agent puts its
  `OpenTelemetryMeterRegistry` into Boot's registry. Bridged meters go through the agent's SDK and OTLP exporter, with
  the same resource (`service.name`, `deployment.environment.name`, ...) and the same Collector pipeline.
- We will **not** add `micrometer-registry-otlp`, `micrometer-registry-prometheus`, Micrometer Tracing or any other
  Micrometer or OpenTelemetry dependency. Micrometer comes with the Actuator (Boot-managed versions), and
  `resilience4j-micrometer` with `resilience4j-spring-boot4`.
- Micrometer meters are **allow-listed**: `management.metrics.enable.all=false`, plus one entry per meter that
  Micrometer owns. A filtered-out meter is never created, so it can't be exported. The list lives in
  `libs/common` (`micrometer-meters.properties`, added at the lowest precedence by `MicrometerMeterDefaults`) for the
  servlet services, and in the gateway's `application.yaml`. A test keeps the two lists equal.
- The initial allow-list is deliberately small: `logback.events`, `hikaricp.connections.timeout`,
  `resilience4j.circuitbreaker.calls`, `resilience4j.circuitbreaker.not.permitted.calls`, `resilience4j.retry.calls`.
  Adding a meter means adding it to both lists. The ownership matrix (strategy §4) says which meters may be added,
  and Prometheus has to show no name collision.
- Metrics that alerts depend on stay on the OTel API for now (`PaymentCircuitBreakerOpen` reads the custom gauge),
  because the bridge is an alpha agent module.

## Consequences

- Easier: library meters are exported with no code and no new dependency. The pipeline, service identity and
  resource attributes don't change, and without the agent (tests, `java -jar`) nothing changes.
- Harder: the bridge is alpha (`2.34.0-alpha`) and hooks into Boot internals. Every agent or Boot upgrade needs a check
  that `logback_events_total` still arrives in Prometheus.
- Bridged `Counter`s create their series only on the first increment (the bridge records with a synchronous OTel
  counter). Before the first connection timeout, `hikaricp_connections_timeout_total` doesn't exist. Before the
  breaker rejects a call, neither does `resilience4j_circuitbreaker_not_permitted_calls_total`. Alerts on them must
  not rely on `increase()` seeing the first event.
- Bridged timers export only count, sum, max and a `+Inf` bucket unless
  `management.metrics.distribution.percentiles-histogram.<meter>` is set. That is fine for rates, not for quantiles.
  *Correction (2026-12-11, strategy §11.3): through the bridge only SLO boundaries
  (`management.metrics.distribution.slo.<meter>`) become buckets; `percentiles-histogram` has no effect.*
- Follow-up: dashboards and alerts for the new signals, and more meters from the strategy's §4 (repository
  latency, Spring AI tokens, process/buffer metrics) one by one.

## Alternatives considered

- **`micrometer-registry-otlp`:** a second exporter with its own endpoint, interval and resource settings to keep in
  sync by hand, and a second connection to the Collector. Kept as the fallback if the bridge stops working with a
  future Boot or agent. If that happens, the bridge is switched off in the same change, so the same meters are never
  exported twice.
- **`micrometer-registry-prometheus` with scraping:** contradicts the push architecture (no scrape jobs,
  `ServiceDown` on `target_info`).
- **Deny-list (disable the known duplicates, export the rest):** every new library or Boot upgrade could start
  exporting new duplicates unnoticed. An allow-list fails closed.
- **Re-implementing the meters with the OTel API:** duplicates what the libraries already measure, and drifts from
  them.
