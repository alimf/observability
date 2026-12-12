---
paths:
  - "**/observability/**"
  - "**/*Metrics.java"
  - "**/*Client.java"
  - "deploy/**"
  - "docker-compose.yml"
  - "compose.app.yml"
---

# Observability conventions

Ship telemetry with every feature.
`§` refers to `docs/instrumentation-strategy.md`.

## Dependencies

- Use only the OTel API (`io.opentelemetry.api.*`, `@WithSpan`); the Java agent provides the SDK.
- No Micrometer registries, tracing bridges, SDK or exporter dependencies.
- Code must tolerate a no-op OTel API (tests, `java -jar`).

## Traces

- Do not duplicate agent instrumentation: HTTP server/client, JDBC, Hikari, JVM, Logback.
- Use `@WithSpan` or `Tracer` for meaningful business steps and outbound calls not covered by the agent.

## Custom metrics (OTel API)

| Concern | Convention |
|---|---|
| Component | One `<Service>Metrics` per service, in `observability` |
| Meter (scope) name | Service package (e.g. `org.alim.order`) |
| Business interface | Intent methods (e.g. `metrics.orderPaymentSuccess()`), never direct meters |
| Metric name | Lowercase `<domain>.<noun>[.<qualifier>]` (e.g. `orders.creation.failures`) |
| Duration | Histogram, `setUnit("s")`, explicit buckets |
| Attributes | Low-cardinality dimensions (e.g. `outcome`, `state`); no IDs, emails or free text |
| Javadoc | Document translated Prometheus name: `.` → `_`, counters + `_total`, unit `s` → `_seconds` |

Never create custom metrics with Micrometer (`MeterRegistry`, `@Timed`).

## Library meters (Micrometer bridge, ADR-0009)

- Export library meters (Resilience4j, Hikari, Logback, etc.) only through the agent's Micrometer bridge,
  and only if allow-listed.
- Check the final ownership matrix (§12.3) before enabling `management.metrics.enable.<meter>=true` in both:
  - `libs/common/.../observability/micrometer-meters.properties`
  - Gateway `application.yaml`
- No duplication of agent metrics or collision with custom metrics.
- Enable meters only for existing, active components; no speculative cache, executor, broker or Resilience4j
  entries (§11.1 lists what to add when they appear).
- Only bridged timers someone takes a quantile of get `management.metrics.distribution.slo.<meter>`:
  - Choose boundaries based on expected operation durations.
  - Use whole units (`2500ms`, not `2.5s`).
  - `percentiles-histogram` has no effect through the bridge (§11.3).

## Logs

- ECS JSON; correlation via MDC/agent.
- Log events and decisions.
- WARN: handled upstream failures. ERROR: human action required.
- Never log secrets or personal data.
- Loki: `trace_id`, `span_id`, `requestId` are structured metadata, never labels (cardinality).

## Pipeline

- Services → OTLP → Collector → backends. Never export directly to Tempo, Loki or Prometheus.
- Only `deploy/otel/collector.yaml` knows Tempo, Loki and Prometheus destinations.
- No service Prometheus scrape jobs, Prometheus endpoints or Docker log shippers; parallel export paths duplicate telemetry.
- Prometheus scrapes infrastructure only, using Compose DNS (e.g. `otel-collector:8888`; `docs/dockerization.md` §4.7).
- Preserve pinned settings in `deploy/otel/agent.properties` required by Prometheus OTLP:
  - Cumulative temporality.
  - Explicit-bucket histograms.
  - Seconds as duration unit.

## Metric ownership (ADR-0010, §12.3)

One owner per metric. Disable duplicates in priority order:

1. Micrometer allow-list.
2. Agent settings.
3. Collector `filter/metric-ownership` (last resort when disabling agent metrics would also remove spans).

- Document new filters and rationale in §12.4.
- Never query filtered metrics: gateway `http_client_request_duration_*`, `/actuator/` routes.
- Instrumentation, filter or version changes: compare active series per family before/after under identical traffic (§12.1).

## Deployment consistency

| Change | Required action |
|---|---|
| New/renamed meter, attribute, Resilience4j instance or service name | In the same change, update `deploy/prometheus/alerts.yml`, `deploy/prometheus/recording-rules.yml` and `deploy/grafana/dashboards/*.json`; grep `deploy/` for old names on renames |
| Framework metric queries | Use recording rules (`job:…`, `name:…`), not repeated expressions |
| Recording rule or alert | Update `deploy/prometheus/tests/`; must pass `promtool test rules` (README: Observability checks) |
| Event counting | Use per-series differences from `:increase5m` rules, not `increase()`: bridged counters start at 1 on their first event, so `increase()` misses it (§13.1) |

## Alerts

- Alert only on actionable conditions; do not duplicate covered symptoms.
- Required: `severity`, `summary`, `description`, and sufficient `for:` to prevent flapping.
- Exception: windowed event alerts (`:increase5m > 0`) may omit `for:`: the window already holds it, and each
  event already hurt a request.
- Liveness: `absent_over_time(target_info{job=...})`; pushed metrics have no `up`.
