---
paths:
  - "**/observability/**"
  - "**/*Metrics.java"
  - "**/*Client.java"
  - "deploy/**"
  - "docker-compose.yml"
---

# Observability conventions

Telemetry is part of every feature, not an afterthought.

## In code

- Use only the OpenTelemetry **API** (`io.opentelemetry.api.*`, `@WithSpan`). Never add Micrometer registries,
  tracing bridges, SDK or exporter dependencies: the Java agent is the SDK. Code must work when the API is a no-op
  (tests, `java -jar`).
- Micrometer meters that libraries already record (Resilience4j, Hikari, Logback, ...) are exported only through the
  agent's Micrometer bridge, and only if allow-listed (ADR-0009). To export another one, add a
  `management.metrics.enable.<meter>=true` entry to **both** `libs/common/.../observability/micrometer-meters.properties`
  and the gateway's `application.yaml`, after checking the ownership matrix (`docs/instrumentation-strategy.md` §4).
  Never export a meter that duplicates an agent metric or collides with a custom one. Don't write new metrics with
  Micrometer (`MeterRegistry`, `@Timed`): business metrics stay on the OTel API.
- A bridged timer needs `management.metrics.distribution.slo.<meter>` boundaries (whole units: `2500ms`, not `2.5s`)
  for quantiles; `percentiles-histogram` has no effect through the bridge (strategy §11.3). Pick them from the
  operation's expected range, and only for timers someone takes a quantile of.
- Enable a library's meters only once the component exists and is used: no Micrometer entries for caches, executors,
  brokers or Resilience4j modules without instances (strategy §11.1 lists what to add when they appear).
- Don't hand-instrument what the agent already covers (HTTP server/client, JDBC, Hikari, JVM, Logback).
  Add spans (`@WithSpan` or the `Tracer`) for meaningful business steps and outbound calls the agent can't see.
- Metrics live in one `<Service>Metrics` component per service, in `observability`, with a meter named after the
  service package (`org.alim.order`). Business code calls intent methods (`metrics.orderPaymentSuccess()`), never
  meters directly.
- Meter names: dot-separated, lowercase, `<domain>.<noun>[.<qualifier>]` (`orders.creation.failures`). Durations
  are histograms in seconds (`setUnit("s")`) with explicit buckets. Use attributes for dimensions (`outcome`,
  `state`) and keep their values low-cardinality: never ids, emails or free text.
- Document the Prometheus form of each meter in the Metrics class Javadoc. Translation: dots → `_`, counters gain
  `_total`, unit `s` → `_seconds`.
- Logs are ECS JSON. Log events and decisions at the right level (WARN for handled upstream failures, ERROR only for
  things a human must act on) and never log secrets or personal data. Correlation fields come from MDC/agent.

## Keep in sync

- A new or renamed meter, attribute, Resilience4j instance or service name → update `deploy/prometheus/alerts.yml`,
  `deploy/prometheus/recording-rules.yml` and `deploy/grafana/dashboards/*.json` in the same change, and grep
  `deploy/` for the old name.
- Dashboards and alerts on framework metrics read the recording rules (`job:…`, `name:…`) rather than repeating
  expressions. A rule or alert change updates `deploy/prometheus/tests/` and passes `promtool test rules` (README,
  "Observability checks"). Count events with the per-series difference the `:increase5m` rules use, not `increase()`:
  bridged counters start at 1 on their first event (strategy §13.1).
- Alert only on what a human must act on, and don't add a second alert for a symptom an existing one covers.
- A new alert needs `severity` and `summary`/`description` annotations, and a `for:` long enough to avoid flapping.
  An alert on events counted over a window (`:increase5m > 0`) may omit `for:`: the window already holds it, and each
  event already hurt a request.
  Use `absent_over_time(target_info{job=...})` for liveness (pushed metrics have no `up`).
- Backends are known only to `deploy/otel/collector.yaml`. Services export OTLP to the collector, never directly
  to Tempo, Loki or Prometheus.
- Never add a Prometheus scrape job, a Prometheus endpoint or a Docker log shipper for the services: they push
  metrics and logs over OTLP, and a second path counts everything twice. Prometheus scrapes infrastructure only, by
  Compose service name (`otel-collector:8888`; `docs/dockerization.md` 4.7).
- One owner per metric (ADR-0010, ownership matrix in `docs/instrumentation-strategy.md` §12.3). Remove a duplicate
  where its source can be switched off: Micrometer allow-list, then agent settings, and only as a last resort the
  Collector's `filter/metric-ownership` (for agent metrics whose instrumentation also produces spans). A new filter
  goes into §12.4 with its reason. Don't query the filtered metrics (the gateway's `http_client_request_duration_*`,
  `/actuator/` routes).
- Keep `deploy/otel/agent.properties`' pinned metric settings (cumulative temporality, explicit-bucket histograms,
  seconds): Prometheus' OTLP receiver depends on them.
- Before and after a change to instrumentation, filters or versions, compare active series per family under the same
  traffic (method in strategy §12.1).
- Loki: `trace_id`, `span_id` and `requestId` are structured metadata. Never promote them to labels (cardinality).
