# PLAN.md

Roadmap for turning this sample into an industry-grade observability solution.

## Current state

- Telemetry: vendor-neutral OpenTelemetry (API in code, Java agent SDK) → OTLP → OpenTelemetry Collector
- Metrics: Collector → Prometheus (OTLP receiver); custom order/user meters via the OTel metrics API
- Traces: Collector → Tempo (100% sampling)
- Logs: OTLP → Collector → Loki (7-day retention), `trace_id`/`requestId` correlation
- Dashboards: Grafana (orders dashboard), provisioned
- Alerts: Prometheus rules → Alertmanager (receiver intentionally empty)

## Next 10 things to implement

### 1. SLOs, SLIs and error-budget burn-rate alerts

Define SLIs (availability, p95/p99 latency, order success rate) per service. Add recording rules and multi-window,
multi-burn-rate alerts (e.g. 14.4x over 1h/5m, 6x over 6h/30m) following the Google SRE workbook. Replace
threshold-only alerts with budget-based ones. Consider Sloth or Pyrra to generate rules and an SLO dashboard.

### 2. Real alert routing, escalation and runbooks

Configure Alertmanager receivers (Slack, PagerDuty/Opsgenie, email) with severity-based routing, grouping, inhibition
(e.g. `ServiceDown` suppresses downstream latency alerts), and silences. Add `runbook_url` and `dashboard_url`
annotations to every alert and write a `docs/runbooks/` page per alert. Add `promtool check rules` and
`amtool check-config` to CI.

### 3. Exemplars: metrics → traces linking

Enable Prometheus exemplar storage and exemplar emission from OTel histograms so latency panels link straight
to the offending Tempo trace. Configure Grafana data source `exemplarTraceIdDestinations`. Complete the
metrics ↔ traces ↔ logs triangle (Tempo → Loki and Loki → Tempo derived fields already partly exist; verify and test).

### 4. Tempo metrics-generator: service graph and RED metrics from traces

Enable Tempo's metrics-generator (`service-graphs`, `span-metrics`) with remote write to Prometheus. Gives a
service map, per-operation rate/error/duration, and a gateway → user/order dependency view with no code changes.
Add a Grafana service-graph dashboard and alerts on edge error rate.

### 5. Harden the OpenTelemetry Collector pipeline

The Collector already fronts all three signals (`deploy/otel/collector.yaml`) with `memory_limiter`/`batch`. Add
`service.version` and other resource attributes, PII/secret redaction, tail-based sampling (keep 100% of errors and
slow traces, sample the rest) so the head sampling rate can drop from 1.0 without losing important traces, a retry/
sending queue per exporter, and run it as an agent + gateway tier.

### 6. Standard dashboards per layer (RED / USE / JVM / DB)

Add provisioned dashboards beyond orders: service RED overview (rate/errors/duration) with variables for service and
environment, JVM (heap, GC, threads, HikariCP pool), Postgres (via `postgres_exporter`: connections, locks, slow
queries, replication), host/container (cAdvisor or node_exporter), Resilience4j (circuit-breaker state, retries),
and a Loki log-volume/error-rate dashboard. Keep them as code in `deploy/grafana/dashboards` with a JSON lint step.

### 7. Synthetic monitoring and black-box probing

Add Prometheus `blackbox_exporter` (or Grafana k6 scheduled runs) that exercises the user journey
register → login → create order through the gateway on a schedule. Alert on probe failure, TLS expiry and latency
from the user's perspective. Detects outages that internal metrics miss, and provides a steady traffic baseline.
Pair with a k6 load-test script to validate SLOs and alerts under load.

### 8. Continuous profiling (Pyroscope) and runtime diagnostics

Add Grafana Pyroscope with the Java agent (or Alloy `pyroscope.java`, if Alloy is reintroduced) for CPU, allocation and
lock profiles, and link
profiles to spans (span profiles) in Grafana. Complements the fourth pillar of observability, and shortens
investigation of the "slow but no error" class of incidents. Add JFR-on-alert capture as a stretch goal.

### 9. Long-term storage, HA and retention policy

Move from single-node, short-retention defaults to production topology: Prometheus remote-write to Mimir or Thanos
(object storage via MinIO locally), Loki and Tempo with S3-compatible backends, per-signal retention and
downsampling, and Prometheus/Alertmanager running as HA pairs. Add backup/restore of Grafana state and a capacity
and cardinality plan (series limits, label allow-lists, `metric_relabel_configs` to drop high-cardinality labels).

### 10. Observability as code, CI validation and self-monitoring

Treat the whole stack as versioned, tested code: CI checks for Prometheus rules (`promtool test rules` with unit
tests for each alert), dashboard JSON schema, Collector/Loki/Tempo config validation, and a contract test that fails
if a metric referenced by alerts/dashboards is renamed (the coupling documented in CLAUDE.md). Add
meta-monitoring: dead-man's-switch (`Watchdog`) alert, alerts on Prometheus/Loki/Tempo/Collector health (scrape
failures, `otelcol_exporter_send_failed_*`, WAL/ingestion lag), and Grafana auth (SSO/RBAC, no anonymous access)
with audit logging. Add a `Makefile`/Gradle task to bring up the stack, generate traffic and run the validations.

## Suggested ordering

| Phase                      | Items                 | Why                                            |
|----------------------------|-----------------------|------------------------------------------------|
| 1: Make alerts trustworthy | 1, 2, 10 (rule tests) | Alerts that page the right person with context |
| 2: Connect the signals     | 3, 4, 5               | Faster root-cause from symptom to trace to log |
| 3: Broaden coverage        | 6, 7, 8               | Dashboards, user-perspective checks, profiling |
| 4: Production-harden       | 9, 10 (remaining)     | Durability, scale, security, self-monitoring   |
