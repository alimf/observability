# Instrumentation strategy: OpenTelemetry first, Micrometer where Spring already measures

**Status:** Accepted (2026-12-11). Steps 1 and 2 of the plan (section 9) are implemented, with an allow-list
instead of the deny-list sketched in section 6 (ADR-0009). Section 10 has the configuration and the measured
results. Section 11 extends the allow-list to the operational gaps family by family. Section 12 reviews the combined
instrumentation and is the current ownership reference (ADR-0010). Section 13 puts the framework metrics to use
(dashboard, recording rules, alerts) and validates the whole pipeline under controlled workloads. Sections 2 to 8
describe the state before the change.

**Summary.** OpenTelemetry stays the primary framework:
- the Java agent is the only SDK and exporter;
- the OTel API is used for business metrics and spans;
- everything leaves over OTLP through the Collector.

Spring Boot, Resilience4j, Spring Data, Spring Security, Spring Cloud Gateway and Spring AI already record many
Micrometer meters in every service. They go nowhere: there is no Micrometer registry, so Boot keeps them in an
in-memory registry nobody reads.

The OTel agent ships a Micrometer bridge, off by default. Switching it on exports those meters through the existing
OTLP pipeline, with the same `service.name`, no new dependency and no second exporter. A one-service experiment shows
it works with Spring Boot 4.2.

The work is filtering. Unfiltered, the bridge triples the series count and duplicates what the agent already
measures. One duplicate is an exact name and label collision: `resilience4j_circuitbreaker_state`.

Contents:

1. [Method and evidence](#1-method-and-evidence)
2. [Current instrumentation inventory](#2-current-instrumentation-inventory)
3. [Missing operational metrics](#3-missing-operational-metrics)
4. [Ownership matrix: OpenTelemetry versus Micrometer](#4-ownership-matrix-opentelemetry-versus-micrometer)
5. [Potential duplicate instrumentation](#5-potential-duplicate-instrumentation)
6. [Recommended Micrometer integration mechanism](#6-recommended-micrometer-integration-mechanism)
7. [Version compatibility and stability](#7-version-compatibility-and-stability)
8. [Impact on dashboards and alerts](#8-impact-on-dashboards-and-alerts)
9. [Implementation plan](#9-implementation-plan)
10. [Implementation and validation (steps 1 and 2)](#10-implementation-and-validation-steps-1-and-2)
11. [Selective instrumentation of the operational gaps](#11-selective-instrumentation-of-the-operational-gaps)
12. [Ownership review: final matrix, filters and inventory](#12-ownership-review-final-matrix-filters-and-inventory)

---

## 1. Method and evidence

| Source | What it showed |
|---|---|
| `build.gradle` files, Gradle `runtimeClasspath` | dependencies and resolved versions (7) |
| Code search for `io.opentelemetry`, `Meter`, `@WithSpan`, `MeterRegistry`, `@Timed`, `@Observed` | custom instruments (2.3) |
| `application.yaml` (each service), `deploy/otel/*`, `deploy/prometheus/*`, `deploy/grafana/*` | Actuator, agent, Collector, rules, dashboards |
| Prometheus series of all four jobs (`/api/v1/series`, last 3 h) | what is actually exported today (2.2) |
| `/actuator/metrics` of every service, exposed temporarily through an environment override | which Micrometer meters exist but aren't exported (2.5) |
| order-service run with `OTEL_INSTRUMENTATION_MICROMETER_ENABLED=true` | whether the agent's Micrometer bridge works with Boot 4.2, what it exports, collisions and series counts (6) |

The overrides were temporary Compose overrides outside the repository, and the containers were recreated with the
committed configuration afterwards.

---

## 2. Current instrumentation inventory

### 2.1 Pipeline

```
service JVM ── OpenTelemetry Java agent 2.34.0 (SDK + auto-instrumentation) ── OTLP/HTTP ──▶ OTel Collector
                 ▲ OTel API 1.68 (custom meters, @WithSpan)                                   ├─▶ Tempo (traces)
                                                                                              ├─▶ Prometheus OTLP receiver (metrics)
                                                                                              └─▶ Loki /otlp (logs)
```

- **Agent:** attached by `bootRun` and by the container image, configured by `deploy/otel/agent.properties`.
  - OTLP http/protobuf for all three signals; metrics exported every 10 s;
  - the MDC `requestId` attached to log records;
  - `service.name` = Gradle project name, which becomes the Prometheus `job`.
- **Collector** (`deploy/otel/collector.yaml`): `memory_limiter`, a `resource/defaults` processor that inserts
  `deployment.environment.name=local`, `batch`, and one exporter per backend. It doesn't filter or rename metrics.
- **No Micrometer registry, tracing bridge or exporter dependency** (`libs/common/AGENTS.md`). `libs/common` exposes
  the agent's `OpenTelemetry` (`GlobalOpenTelemetry.get()`), which is a no-op without the agent (tests,
  `java -jar` without the agent).
- **Actuator:** exposes `health` and `info` only. Probe groups: `liveness` = process only, `readiness` = process plus
  the own database (`docs/dockerization.md` 4.6). `/actuator/metrics` and `/actuator/prometheus` aren't exposed.
  order-service sets `management.health.circuitbreakers.enabled=true`. No `management.metrics.*` settings exist.

### 2.2 What is exported today (Prometheus, all four jobs)

| Area | Metrics (Prometheus names) | Source | Services |
|---|---|---|---|
| HTTP server | `http_server_request_duration_seconds` (`http_route`, method, status), histogram with semconv buckets 5 ms–10 s | agent (stable semconv) | all; on the gateway `http_route` is the route id (`user-service`, ...) |
| HTTP client | `http_client_request_duration_seconds` (`server_address`, status, `error_type`) | agent | gateway (to the services), order and product (JWKS) |
| JVM memory | `jvm_memory_used_bytes`, `_committed_bytes`, `_limit_bytes`, `_used_after_last_gc_bytes` (by pool and type) | agent runtime-telemetry | all |
| Garbage collection | `jvm_gc_duration_seconds` (`jvm_gc_name`, `jvm_gc_action`) | agent | all |
| Threads, classes | `jvm_thread` (count by daemon and state), `jvm_class`, `jvm_class_loaded_total`, `jvm_class_unloaded_total` | agent | all |
| CPU | `jvm_cpu_time_seconds_total`, `jvm_cpu_recent_utilization_ratio`, `jvm_cpu` (count) | agent | all |
| Connection pool | `db_client_connections_usage` (idle/used), `_max`, `_idle_min`, `_pending_requests`, `_create_time_milliseconds`, `_wait_time_milliseconds`, `_use_time_milliseconds` (`pool_name`) | agent HikariCP instrumentation (older experimental semconv names, milliseconds) | user, order, product |
| JDBC queries | none as metrics; every statement is a span | agent JDBC instrumentation (traces only) | user, order, product |
| Business | `orders_created_total`, `orders_creation_failures_total`, `orders_payment_success_total`, `orders_creation_duration_seconds` (custom buckets 25 ms–10 s), `users_registered_total`, `users_logins_total` (`outcome`) | custom, OTel API | order, user |
| Resilience | `resilience4j_circuitbreaker_state` (`name`, `state`; 1 for the current state) | custom OTel gauge in `OrderMetrics`, named after Resilience4j's Micrometer gauge | order |
| Pipeline self-metrics | `otlp_exporter_seen_total`, `otlp_exporter_exported_total`, `processedSpans_total`, `processedLogs_total`, `queueSize_ratio` | agent SDK | all |
| Liveness of the push | `target_info` (resource attributes) | Prometheus OTLP receiver | all |

Not covered at all: executors, Tomcat, caches, messaging, log-event counts, process/OS, JVM buffer pools, retries,
circuit-breaker call outcomes, repository or query latency, Spring AI.

### 2.3 Custom instrumentation in code

| Where | What | API |
|---|---|---|
| `order-service/.../observability/OrderMetrics` | the four `orders.*` instruments; the `resilience4j.circuitbreaker.state` gauge read from `CircuitBreakerRegistry` | OTel metrics API |
| `user-service/.../observability/UserMetrics` | `users.registered`, `users.logins{outcome}` | OTel metrics API |
| `SimulatedPaymentClient.authorize` | span `payment authorize` with `order.id` | `@WithSpan`, `@SpanAttribute` |
| `OrderAssistant` | span `order assistant chat` | `@WithSpan` |

No `MeterRegistry`, `@Timed`, `@Observed` or `@Counted` anywhere.

### 2.4 Rules and dashboards (consumers)

- `deploy/prometheus/alerts.yml`:
  - `ServiceDown` uses `target_info`;
  - `HighLoginFailureRate` uses `users_logins_total`;
  - `HighOrderFailureRate` and `HighOrderCreationLatencyP99` use the `orders_*` metrics;
  - `PaymentCircuitBreakerOpen` uses `resilience4j_circuitbreaker_state{name="paymentClient",state="open"}`.
- `deploy/grafana/dashboards/orders-dashboard.json` has four panels on `orders_created_total`,
  `orders_creation_failures_total`, `orders_payment_success_total`, `orders_creation_duration_seconds_bucket` and
  `resilience4j_circuitbreaker_state`.
- No dashboard or alert uses HTTP, JVM or connection-pool metrics, although they are exported.

### 2.5 Micrometer meters that already exist, unexported

`spring-boot-starter-actuator` brings Micrometer 1.18, and Boot auto-configures binders into an internal
`SimpleMeterRegistry`. Listed from `/actuator/metrics`:

| Group | Meters | Services |
|---|---|---|
| JVM (Micrometer names) | `jvm.memory.*`, `jvm.gc.pause`, `jvm.gc.overhead`, `jvm.gc.memory.allocated/promoted`, `jvm.gc.live.data.size`, `jvm.gc.max.data.size`, `jvm.gc.cpu.time`, `jvm.threads.*`, `jvm.classes.*`, `jvm.compilation.time`, `jvm.info`, **`jvm.buffer.count/memory.used/total.capacity`** | all |
| Process and system | **`process.files.open/max`**, `process.cpu.usage`, `process.cpu.time`, **`process.uptime`**, `process.start.time`, **`system.cpu.usage`**, `system.cpu.count`, **`system.load.average.1m`**, `disk.free/total` | all |
| Startup | **`application.started.time`**, **`application.ready.time`** | all |
| Logging | **`logback.events`** (`level`) | all |
| HTTP | `http.server.requests`; `http.client.requests` (gateway) | all |
| Gateway | **`spring.cloud.gateway.requests`** (`routeId`, `outcome`, `status`, `httpMethod`), `spring.cloud.gateway.routes.count` | gateway |
| Connection pool | `hikaricp.connections.*` (incl. **`hikaricp.connections.timeout`**, `.acquire`, `.usage`, `.creation`), `jdbc.connections.*` | user, order, product |
| Data access | **`spring.data.repository.invocations`** (`repository`, `method`, `state`, `exception`) | user, order, product |
| Executors | **`executor.active`, `.queued`, `.queue.remaining`, `.pool.size/core/max`, `.completed`** (Boot's `applicationTaskExecutor`) | all |
| Security | `spring.security.authentications`, `.authorizations`, `.http.secured.requests`, `.filterchains` and about 30 `spring.security.filterchains.*.before/after` counters | user, order, product |
| Tomcat | `tomcat.sessions.*` (no thread metrics: they need `server.tomcat.mbeanregistry.enabled`) | user, order, product |
| Resilience4j | **`resilience4j.circuitbreaker.calls`** (`kind`: successful/failed/ignored), **`.failure.rate`**, **`.slow.call.rate`**, **`.slow.calls`**, **`.not.permitted.calls`**, `.buffered.calls`, `.state`; **`resilience4j.retry.calls`** (`kind`: successful/failed with or without retry) | order |
| Spring AI (expected, not observed) | `gen_ai.client.operation` (latency), `gen_ai.client.token.usage` (input/output tokens), `spring.ai.chat.client.*`. Registered on the first chat call, which the experiment didn't make (no `ANTHROPIC_API_KEY`) | order |
| Scheduling (expected, not observed) | `tasks.scheduled.execution` for `ConversationStore`'s hourly `@Scheduled` cleanup | order |

Bold marks the meters that fill a gap (section 3). The rest duplicate the agent or aren't useful (section 5).

---

## 3. Missing operational metrics

The gaps that matter for this system, by value. "Micrometer" means the meter already exists (2.5) and only needs
exporting.

| Priority | Gap | Why it matters here | Filled by |
|---|---|---|---|
| High | **Payment resilience outcomes:** circuit-breaker calls by kind, failure rate, slow calls, not-permitted calls; retry calls by kind | Payment fails 10% at random, so retries and breaker trips are the main failure mode of the system. Today only the breaker *state* is visible; retries are invisible | Micrometer (Resilience4j binder) |
| High | **AI assistant usage:** token usage (input/output), operation latency, errors | Direct cost driver; latency dominates `/chat` | Micrometer (Spring AI observations); the agent has no Anthropic instrumentation |
| High | **Repository / query latency** | JDBC is only visible per trace. No metric shows which repository method is slow or failing | Micrometer `spring.data.repository.invocations` |
| Medium | **Connection-pool timeouts and acquire latency as a histogram** | The agent's pool metrics have pending requests and wait time but no timeout counter; a timeout is a 500 to the caller | Micrometer `hikaricp.connections.timeout` (the agent's other pool metrics stay) |
| Medium | **Log events by level** | A cheap, label-free error-rate signal per service, independent of Loki queries | Micrometer `logback.events` |
| Medium | **Process and OS:** open files vs limit, uptime, process and system CPU usage, load | File descriptor exhaustion and restarts aren't visible. `jvm_cpu_recent_utilization_ratio` is the only CPU signal | Micrometer `process.*`, `system.*` (alternative: the agent's experimental runtime telemetry, see 7) |
| Medium | **Direct/buffer memory** | The gateway is Netty-based; direct-memory growth is outside the heap pools the agent reports | Micrometer `jvm.buffer.*` |
| Medium | **Startup time** | Regressions in start-up time affect the 90 s health-check window and future Kubernetes startup probes | Micrometer `application.started.time`, `application.ready.time` |
| Low | **Executor saturation** (active, queued, remaining) | Boot's `applicationTaskExecutor`. Little used today, so it's only worth exporting once work is offloaded to it | Micrometer `executor.*` |
| Low | **Scheduled task duration and failures** | The hourly conversation cleanup can fail silently | Micrometer `tasks.scheduled.execution` |
| Low | **Tomcat thread pool saturation** | Request queueing under load is invisible | Micrometer `tomcat.threads.*` after `server.tomcat.mbeanregistry.enabled=true` |
| – | Caches | no cache in the code (no `@Cacheable`, `CacheManager`, Caffeine) | not applicable until one exists; then Micrometer's cache binders |
| – | Messaging | no broker in the system | not applicable; when one is added, the agent instruments Kafka/RabbitMQ clients (OTel owns it) |
| – | Container CPU/memory and throttling | outside the JVM | cAdvisor (`docs/dockerization.md` follow-ups), not Micrometer |

---

## 4. Ownership matrix: OpenTelemetry versus Micrometer

The rules:
1. **Traces and logs are OpenTelemetry only.** No Micrometer Tracing bridge.
2. **Where the agent measures something under stable semantic conventions, OTel owns the metric**, and the Micrometer
   equivalent is switched off.
3. **Business metrics are written with the OTel API** in code.
4. **Micrometer owns only what the agent doesn't measure and a Spring library already does.** Its meters are exported
   *through the agent* (section 6), so OTel stays the only SDK and pipeline.

| Area | Owner | Metric(s) | Micrometer equivalent |
|---|---|---|---|
| HTTP server | OTel agent | `http.server.request.duration` | `http.server.requests`: disable |
| HTTP client | OTel agent | `http.client.request.duration` | `http.client.requests`: disable |
| Gateway per route | OTel agent (`http_route` = route id) | `http.server.request.duration` | `spring.cloud.gateway.requests`: disable |
| JVM memory, GC, threads, classes, CPU | OTel agent | `jvm.memory.*`, `jvm.gc.duration`, `jvm.thread.count`, `jvm.class.*`, `jvm.cpu.*` | `jvm.memory.*`, `jvm.gc.pause`, `jvm.threads.*`, `jvm.classes.*`, `jvm.info`: disable |
| JVM buffer pools | Micrometer | `jvm.buffer.*` | (OTel has it only in experimental runtime telemetry) |
| GC overhead, allocation | Micrometer (optional) | `jvm.gc.overhead`, `jvm.gc.memory.allocated` | keep only if a dashboard uses them |
| Process, system | Micrometer | `process.files.*`, `process.uptime`, `process.cpu.usage`, `system.cpu.usage`, `system.load.average.1m` | `process.cpu.time`: disable (agent `jvm.cpu.time`) |
| Startup | Micrometer | `application.started.time`, `application.ready.time` | – |
| Connection pool (state) | OTel agent | `db.client.connections.*` | `hikaricp.connections.*`, `jdbc.connections.*`: disable, except below |
| Connection-pool timeouts | Micrometer | `hikaricp.connections.timeout` | (agent has no equivalent today) |
| JDBC statements | OTel agent | spans | – |
| Repository latency | Micrometer | `spring.data.repository.invocations` | – |
| Executors, scheduled tasks | Micrometer | `executor.*`, `tasks.scheduled.execution` | – |
| Tomcat threads | Micrometer (when enabled) | `tomcat.threads.*` | `tomcat.sessions.*`: disable (stateless API) |
| Logging | OTel agent (log records); Micrometer (counts) | log records over OTLP; `logback.events` | – |
| Security | OTel agent (HTTP status codes) | – | `spring.security.*`: disable (≈30 counters, little operational value) |
| Resilience4j | Micrometer, except the state gauge for now | `resilience4j.circuitbreaker.*`, `resilience4j.retry.calls` | `resilience4j.circuitbreaker.state`: see 5 (collision) |
| Circuit-breaker state | OTel API (custom), for now | `resilience4j.circuitbreaker.state` | Micrometer's identical gauge: disable until the bridge is proven, then consider deleting the custom one |
| Spring AI | Micrometer (observations) | `gen_ai.client.operation`, `gen_ai.client.token.usage` | – |
| Business | OTel API (custom) | `orders.*`, `users.*` | – |
| Messaging, caches | n/a today | – | – |

---

## 5. Potential duplicate instrumentation

Measured with the bridge switched on in order-service: **225 active series per instance without the bridge
(user-service), 684 with it (order-service)**, and 177 instead of about 35 metric names.

| Duplicate | OTel name | Micrometer name | Effect if both are exported |
|---|---|---|---|
| **Circuit-breaker state** | `resilience4j_circuitbreaker_state{name,state}` (custom) | `resilience4j_circuitbreaker_state{name,state}` (Resilience4j binder) | **Exact collision, observed.** Same name and labels (state values match: `closed`, `open`, `half_open`, `disabled`, `forced_open`, `metrics_only`). Prometheus 2.54 doesn't keep the OTel scope as a label, so one sample per labelset survives (6 series per instance instead of 12). Today the values agree; after a divergence (e.g. a second breaker registered differently) the alert could read either. Must be resolved before the bridge is enabled |
| HTTP server | `http_server_request_duration_seconds` | `http_server_requests_seconds` | two latency metrics per request with different labels (`http_route` vs `uri`) and buckets |
| HTTP client | `http_client_request_duration_seconds` | `http_client_requests_seconds` (gateway) | same |
| Gateway routes | `http_server_request_duration_seconds{http_route="<route id>"}` | `spring_cloud_gateway_requests_seconds{routeId}` | same requests counted twice |
| JVM memory | `jvm_memory_used_bytes{jvm_memory_pool_name,jvm_memory_type}` | `jvm_memory_used_bytes{area,id}` | **same Prometheus name, different labels**: both series live under one name and break `sum(jvm_memory_used_bytes)` |
| JVM memory after GC | `jvm_memory_used_after_last_gc_bytes` | `jvm_memory_used_after_last_gc_bytes` (and `jvm_memory_usage_after_gc`) | same name clash |
| JVM committed | `jvm_memory_committed_bytes` | `jvm_memory_committed_bytes` | same name clash |
| GC | `jvm_gc_duration_seconds` | `jvm_gc_pause_seconds` | duplicate measurement |
| Threads, classes | `jvm_thread`, `jvm_class_*` | `jvm_threads_*`, `jvm_classes_*` | duplicate measurement |
| CPU | `jvm_cpu_time_seconds_total` | `process_cpu_time_nanoseconds_total` | duplicate, different unit |
| Connection pool | `db_client_connections_*` | `hikaricp_connections_*`, `jdbc_connections_*` | three views of one pool |
| Security | (HTTP status on `http_server_request_duration`) | `spring_security_*` (≈35 names) | volume, little value |

Also noise, not a duplicate: the readiness health checks (every 10 s per service, every 2 s while starting) are in
`http_server_request_duration_seconds{http_route="/actuator/health/**"}` and inflate request rates. Dashboards should
exclude `http_route=~"/actuator.*"`. A Collector `filter` processor could drop them, at the cost of not seeing probe
latency.

---

## 6. Recommended Micrometer integration mechanism

**Recommendation: the OpenTelemetry agent's Micrometer bridge, plus Micrometer meter filters in Spring Boot
configuration.**

- **Enable:** `otel.instrumentation.micrometer.enabled=true` in `deploy/otel/agent.properties` (or the
  `OTEL_INSTRUMENTATION_MICROMETER_ENABLED` variable). The agent's `spring-boot-actuator-autoconfigure` instrumentation
  adds an `OpenTelemetryMeterRegistry` to Boot's composite registry. Every Boot-bound meter is then recorded by the
  agent's SDK and exported with the other metrics.
- **Verified** with Boot 4.2.0 and agent 2.34.0 (order-service):
  - executor, Hikari, JVM, logback, process, Resilience4j, Spring Data and Spring Security meters arrived in
    Prometheus under `job="order-service"`, with the same resource attributes;
  - no error in the service or Collector logs.
- **No new dependency.** Micrometer 1.18 comes with the Actuator, and `resilience4j-micrometer` with
  `resilience4j-spring-boot4`. Without the agent (tests, plain `java -jar`) nothing changes: Boot keeps its in-memory
  registry, as today.
- **Filter with Boot properties** (`management.metrics.enable.<prefix>=false`) so only the meters owned by Micrometer
  (section 4) are created. Sketch, to be validated during implementation (Boot 4 property names, per-service
  differences). *Implemented as an allow-list instead (`enable.all=false` plus the owned meters), see section 10:*

  ```yaml
  management:
    metrics:
      enable:
        http.server.requests: false        # agent: http.server.request.duration
        http.client.requests: false        # agent: http.client.request.duration
        spring.cloud.gateway.requests: false
        jvm.memory: false                  # agent: jvm.memory.*
        jvm.gc.pause: false                # agent: jvm.gc.duration
        jvm.threads: false
        jvm.classes: false
        jvm.info: false
        process.cpu.time: false            # agent: jvm.cpu.time
        jdbc.connections: false            # agent: db.client.connections.*
        hikaricp: false
        hikaricp.connections.timeout: true # the one pool metric the agent lacks (more specific wins)
        tomcat.sessions: false
        spring.security: false
        resilience4j.circuitbreaker.state: false   # the custom OTel gauge owns it (section 5)
      distribution:
        percentiles-histogram:             # without this, bridged timers export only a +Inf bucket
          spring.data.repository.invocations: true
          resilience4j.circuitbreaker.calls: true
          gen_ai.client.operation: true
          hikaricp.connections.acquire: true
  ```

  Shared defaults belong in one place (e.g. an `EnvironmentPostProcessor` or a default properties file in
  `libs/common`), with per-service additions in their `application.yaml`. The gateway doesn't depend on
  `libs/common`, so it needs its own copy.
- **Histograms:** confirmed in the experiment. Bridged Micrometer timers without a configured distribution arrive
  with only a `+Inf` bucket (count and sum, no percentiles). The agent's own histograms have semconv buckets. Every
  timer that a dashboard or alert takes a quantile of needs explicit SLO buckets. *Correction (section 11.3): through
  the bridge only `slo` boundaries become buckets; `percentiles-histogram` has no effect.*
- **Naming:** bridged meters keep Micrometer names, translated by the OTLP-to-Prometheus mapping
  (`resilience4j.circuitbreaker.calls` becomes `resilience4j_circuitbreaker_calls_seconds_*`; counters get `_total`).
  They also bring Micrometer's `_max` gauges. They don't follow OTel semantic conventions, which is acceptable for
  library-specific meters that have no semconv equivalent.

Alternatives considered:

| Option | Why not |
|---|---|
| `micrometer-registry-otlp` (Boot's OTLP metrics export) | A second exporter beside the agent: its own endpoint, push interval and resource configuration (`service.name` and `deployment.environment.name` would have to be kept in sync by hand), a second connection to the Collector, and it exports everything Boot binds, duplicates included. Stable, but splits the pipeline |
| `micrometer-registry-prometheus` + scraping | Contradicts the push architecture (no scrape jobs for services, `ServiceDown` built on `target_info`); needs the metrics endpoint exposed and secured |
| `opentelemetry-micrometer-1.5` library as a `MeterRegistry` bean in `libs/common` | The same bridge without relying on the agent's Boot hook. Adds an alpha dependency; only worth it if the agent's hook breaks with a future Boot (fallback, see 7) |
| Rewrite the gaps with the OTel API in our code | Re-implements what Resilience4j, Spring Data, Hikari and Spring AI already measure; more code, and it drifts from the libraries |
| Micrometer Tracing (`micrometer-tracing-bridge-otel`) | Not needed: the agent already traces everything; a second tracing path creates duplicate or broken spans |
| Agent's experimental runtime telemetry (`otel.instrumentation.runtime-telemetry.emit-experimental-telemetry`) for buffers, CPU, file descriptors | A valid OTel-only alternative for the JVM and process gaps (OTel names, one owner). Experimental names may change; it doesn't cover the Spring-specific gaps. Worth evaluating together with step 1 of the plan |

---

## 7. Version compatibility and stability

| Component | Version (resolved) | Stability notes |
|---|---|---|
| Spring Boot | 4.2.0 | Metrics auto-configuration moved packages in Boot 4 (`spring-boot-micrometer-metrics`). The agent's Boot hook still works (verified), but it relies on Boot internals: `AutoConfigurationImportSelector` and `CompositeMeterRegistry` |
| Micrometer | 1.18.0 (`micrometer-core`, `-observation`, `-commons`) | Stable API. Meter names of Boot binders are stable within a minor line |
| OpenTelemetry Java agent | 2.34.0; the Micrometer module is versioned **`2.34.0-alpha`** | **Alpha, off by default.** Settings: `otel.instrumentation.micrometer.enabled`, `.base-time-unit` (default seconds), `.prometheus-mode.enabled`, `.histogram-gauges.enabled`. Treat every agent upgrade as needing a check that the bridged meters still arrive |
| OpenTelemetry API | 1.68.0 | Stable; custom instruments unaffected |
| resilience4j-micrometer | 2.4.0 (via `resilience4j-spring-boot4`) | Meter names (`resilience4j.circuitbreaker.*`, `resilience4j.retry.calls`) are stable and documented |
| HikariCP | 7.1.0 | Micrometer tracker built in; agent instrumentation reports older experimental `db.client.connections.*` names in **milliseconds**. They will change when the agent adopts the stable database-pool semconv: a future rename for any dashboard built on them |
| Spring AI | 2.1.0 | Observations follow OTel GenAI semconv names (`gen_ai.*`), which are still in development upstream |
| Spring Cloud Gateway | 5.1 (2026.0) | `spring.cloud.gateway.requests` duplicates the agent; to be disabled |
| Prometheus | 2.54.1, OTLP receiver (feature flag) | Doesn't add `otel_scope_name` as a label, so equal names from different instrumentation scopes collide (observed). Prometheus 3 changes OTLP name translation (`--web.enable-otlp-receiver`, UTF-8 names): an upgrade renames *all* pushed metrics, independent of this plan |

Guard rails for the implementation:
- **Bridge check after upgrades:** after any agent or Boot upgrade, check that a representative bridged metric
  (e.g. `resilience4j_circuitbreaker_calls_seconds_count`) still arrives.
  - An automated check fits the container smoke test: query Prometheus after the run.
  - If the agent hook breaks, fall back to the `opentelemetry-micrometer-1.5` library bean.
- **Keep alert-critical metrics independent of the alpha bridge:** for now, `PaymentCircuitBreakerOpen` keeps reading
  the custom OTel gauge.
- **Cardinality:** `spring.data.repository.invocations` (repository × method × state × exception) and
  `logback.events` (level) are bounded. `http.*` meters with `uri` would not be, which is another reason to keep them
  disabled.

---

## 8. Impact on dashboards and alerts

**Existing alerts and the orders dashboard are unaffected** if the plan is followed. They only use `target_info`, the
custom `orders_*`/`users_*` metrics and `resilience4j_circuitbreaker_state`, and none of those change: the
Micrometer state gauge is disabled, so the custom one remains the only writer.

Two things would break the existing consumers:
- **Enabling the bridge without filters:** `resilience4j_circuitbreaker_state` gets two writers (section 5). Any
  future JVM panel on `jvm_memory_used_bytes` would mix two label schemes.
- **Deleting the custom state gauge later** in favour of Micrometer's: transparent to `PaymentCircuitBreakerOpen` and
  the dashboard panel (same name, same labels, same values). It just moves the alert onto the alpha bridge (section
  7).

Series growth, per service instance:
- 684 active series unfiltered with the bridge, against 225 without it.
- With the filters in section 6, the estimate is roughly +60–120 per service (Resilience4j and repository histograms
  dominate).
- That's well within a single Prometheus.

New panels and alerts this enables (not part of this document's scope):

| Signal | Suggested use |
|---|---|
| `resilience4j_retry_calls_total{kind}` | "payments needing retries" panel; alert when `failed_with_retry` rises |
| `resilience4j_circuitbreaker_failure_rate`, `_not_permitted_calls_total` | breaker panel next to the state; requests rejected while open |
| `hikaricp_connections_timeout_total` | alert on any increase (callers got 500s) |
| `logback_events_total{level="error"}` | per-service error-rate panel and alert |
| `process_files_open_files / process_files_max_files` | alert above 80% |
| `jvm_buffer_memory_used_bytes` | gateway direct-memory panel |
| `spring_data_repository_invocations_seconds_bucket` | slowest repository methods (p95) |
| `gen_ai_client_token_usage_total` | assistant token usage and cost panel |
| `application_ready_time_seconds` | startup-time trend against the 90 s health-check window |

The `.claude/rules/observability.md` contract still holds: renaming a meter or the `paymentClient` instance breaks
alerts and dashboards. New alerts must use the Prometheus form of the bridged names.

---

## 9. Implementation plan

Each step is separately reviewable and keeps OTel as the only SDK and exporter. Steps 1 and 2 are done
(section 10).

1. **Filters first:** add the `management.metrics.enable.*` and `percentiles-histogram` settings (shared defaults
   plus per-service). No visible effect yet: the meters stay in Boot's in-memory registry. Unit test: the disabled
   meters aren't registered (`MeterRegistry` in a Boot test).
2. **Enable the bridge:** `otel.instrumentation.micrometer.enabled=true` in `agent.properties`. Verify in Prometheus:
   - the expected names arrive;
   - no duplicate `resilience4j_circuitbreaker_state` (6 series per instance, one writer);
   - series count per instance;
   - existing alerts and dashboard unchanged.
3. **Dashboards and alerts** for the new signals (section 8), following `.claude/rules/observability.md`.
4. **Optional:** evaluate the agent's experimental runtime telemetry for buffers, CPU and file descriptors (OTel
   owner) against Micrometer's `process.*`/`jvm.buffer.*`, and pick one owner. Enable Tomcat MBeans for thread-pool
   metrics.
5. **Later:** once the bridge has held through an agent upgrade, decide whether to delete the custom
   circuit-breaker gauge in favour of Resilience4j's (same series).

---

## 10. Implementation and validation (steps 1 and 2)

Decision record: [ADR-0009](adr/0009-micrometer-meters-through-the-otel-agent-bridge.md).

### 10.1 Dependency decisions

| Decision | Why |
|---|---|
| No new dependency | Micrometer 1.18 already comes with `spring-boot-starter-actuator` (Boot-managed). `resilience4j-micrometer` 2.4.0 comes with `resilience4j-spring-boot4`. The bridge is part of the agent 2.34.0 that every service already runs |
| Export through the agent's bridge | Same SDK, OTLP exporter, resource and Collector route as every other metric (section 6) |
| No `micrometer-registry-otlp` | It's the fallback if the bridge breaks (ADR-0009). Never enabled together with the bridge, so no meter is exported twice |
| No `micrometer-registry-prometheus`, no Micrometer Tracing | No documented requirement. Metrics are pushed, and the agent owns traces |
| Existing Actuator reused | Boot's metrics auto-configuration, binders and `PropertiesMeterFilter` do the filtering. No `MeterRegistry` or `MeterFilter` code |

### 10.2 Configuration

| Where | Setting | Effect |
|---|---|---|
| `deploy/otel/agent.properties` (also baked into the image) | `otel.instrumentation.micrometer.enabled=true` | The agent adds its `OpenTelemetryMeterRegistry` to Boot's registry. It is the same singleton that it adds to `Metrics.globalRegistry` (checked in the agent's classes), so Boot's filters apply to both paths. `OTEL_INSTRUMENTATION_MICROMETER_ENABLED=false` switches it off |
| `libs/common`: `org/alim/common/observability/micrometer-meters.properties`, loaded by `MicrometerMeterDefaults` (an `EnvironmentPostProcessor` in `META-INF/spring.factories`) at the lowest precedence | `management.metrics.enable.all=false` + the allow-list below | user, order and product service. A service's `application.yaml` or `MANAGEMENT_METRICS_ENABLE_*` can override any entry. A property source instead of each `application.yaml`, so tests (whose `application.yaml` shadows the main one) see the same meters |
| `services/api-gateway/src/main/resources/application.yaml` | the same list under `management.metrics.enable` (bracketed keys) | The gateway doesn't use `libs/common`. Its `MicrometerMetersTest` fails if the two lists differ |

Initial allow-list (minimal, to validate the integration):

| Meter | Prometheus series | Services | Gap (section 3) |
|---|---|---|---|
| `logback.events` | `logback_events_total{level}` | all | log events by level |
| `hikaricp.connections.timeout` | `hikaricp_connections_timeout_total{pool}` | user, order, product | pool timeouts |
| `resilience4j.circuitbreaker.calls` | `resilience4j_circuitbreaker_calls_seconds_{count,sum,bucket}{name,kind}`, `resilience4j_circuitbreaker_calls_max_seconds` | order | breaker call outcomes |
| `resilience4j.circuitbreaker.not.permitted.calls` | `resilience4j_circuitbreaker_not_permitted_calls_total{name,kind}` | order | calls rejected while open |
| `resilience4j.retry.calls` | `resilience4j_retry_calls_total{name,kind}` | order | payment retries |

Everything else is not created, including all the duplicates in section 5 and Resilience4j's
`resilience4j.circuitbreaker.state` (the custom OTel gauge stays the only writer). No `percentiles-histogram` yet:
nothing takes a quantile of a bridged timer.

Tests (no agent, so they check the registry, not the export):
- `MicrometerMetersTest` (order-service): the registry holds exactly the five meters.
- `MicrometerMetersTest` (gateway): the registry holds only `logback.events`, and the allow-list equals libs/common's.
- `MicrometerMeterDefaultsTest` (libs/common): the defaults are added, and application configuration overrides them.

### 10.3 Validation (2026-12-11, all services in containers)

Setup: `docker compose -f docker-compose.yml -f compose.app.yml up -d --build`, agent 2.34.0, Boot 4.2.0,
Prometheus 2.54.1. The baseline is the same images with `OTEL_INSTRUMENTATION_MICROMETER_ENABLED=false` (temporary
override file outside the repository). Traffic through the gateway: 1 registration, 1 failed login, then 60
(baseline) or 100 (bridge on) orders plus product list reads. All orders got 201. Counted are series with a sample in
the last 30 s (`/api/v1/series`), so series from earlier containers don't count.

| Job | Series, bridge off | Series, bridge on | Metric names off → on | Micrometer series added |
|---|---|---|---|---|
| api-gateway | 247 | 252 | 26 → 27 | `logback_events_total` ×5 |
| user-service | 208 | 213 | 38 → 39 | `logback_events_total` ×5 |
| order-service | 191 | 209 | 45 → 51 | `logback_events_total` ×5, `resilience4j_retry_calls_total` ×4, `resilience4j_circuitbreaker_calls_seconds_{count,sum,bucket}` ×2 each, `resilience4j_circuitbreaker_calls_max_seconds` ×3 |
| product-service | 154 | 159 | 36 → 37 | `logback_events_total` ×5 |

Results:
- **Micrometer meters reach Prometheus through the Collector** under the right `job`, with the same resource
  attributes as the agent's metrics (`target_info` unchanged: `deployment_environment_name`, `service_version`,
  `container_id`, ...). Values are plausible: `resilience4j_retry_calls_total{kind="successful_with_retry"}` = 5 and
  `resilience4j_circuitbreaker_calls_seconds_count{kind="failed"}` = 5 for 100 orders, about the simulated 10%
  decline rate after first attempts. `logback_events_total{level="info"}` follows the request log.
- **No duplicates:** no Micrometer HTTP, JVM, Hikari-state, security, executor or gateway series.
  `resilience4j_circuitbreaker_state` has 6 series per instance, as before (one writer).
- **Series growth:** +5 per service, +18 for order-service, against 684 unfiltered in section 5 and the +60–120
  estimate in section 8.
- **Not exported yet: `hikaricp_connections_timeout_total` and `resilience4j_circuitbreaker_not_permitted_calls_total`.**
  `/actuator/metrics` (exposed temporarily on order-service, with the agent) lists exactly the five allow-listed
  meters, and both counters are registered at 0. The bridge maps a Micrometer `Counter` to a synchronous OTel counter
  that only records on `increment()`, so the series appears with the first timeout or rejected call. Neither
  happened in the run: the breaker didn't open, and the pool didn't run out. Function counters (`retry.calls`) are
  exported from the start. Zero-valued `logback_events_total` levels (`trace`, `debug`, `error`) were exported; why
  they appear while the other two counters don't was not established.
- **Timer buckets:** `resilience4j_circuitbreaker_calls_seconds_bucket` has only `le="+Inf"`, as expected without
  `percentiles-histogram`. The `_max` gauge is named `resilience4j_circuitbreaker_calls_max_seconds` (not
  `..._seconds_max`).
- **Alerts unchanged:** all five rules evaluate with `health=ok`. The orders dashboard's queries are unchanged.
- **No errors:** no bridge, exporter or Collector errors in the logs. Only the usual startup warnings.

Open points for step 3:
- Alerts on the two lazily created counters must handle the missing series. For example, compare with
  `absent(...)` or alert on the value itself, since `increase()` misses a series that starts at 1.
- Add buckets for `resilience4j.circuitbreaker.calls` before a latency quantile panel uses it. *Done in section 11,
  with `slo` boundaries: `percentiles-histogram` has no effect through the bridge.*

---

## 11. Selective instrumentation of the operational gaps

The allow-list from section 10, extended family by family (2026-12-11). Only existing components are instrumented, and
only with framework binders and observations: no caches, messaging, resilience instances or custom meters were
added to have something to measure. Configuration: `libs/common/.../observability/micrometer-meters.properties`
(each entry is commented there) and its copy in the gateway's `application.yaml`.

### 11.1 Ownership per family

"Agent coverage" was checked in Prometheus and in the agent 2.34.0 jar (its instrumentation modules).

| Family | Agent coverage | Owner and decision | Meters (instrument) | Tags (bounded by) |
|---|---|---|---|---|
| **HikariCP** utilization, pending requests, acquisition latency | yes: `db_client_connections_usage{state=idle\|used}`, `_max`, `_idle_min`, `_pending_requests`, `_wait_time_milliseconds` (histogram, default buckets 0–10 s), `_create_time`, `_use_time` | **Agent.** Micrometer's `hikaricp.connections`, `.active`, `.pending`, `.acquire`, `.usage` would duplicate them: off | – | – |
| HikariCP timeouts | no | **Micrometer** (unchanged from section 10) | `hikaricp.connections.timeout` (counter) | `pool` (one per service) |
| **Executors** (`applicationTaskExecutor`, `taskScheduler`) | no metrics (the agent's executor module only propagates context) | **Off.** No `@Async`, no offloaded work: `executor.completed` stayed at 0 for both under load (temporary probe). Pool gauges of idle pools add no visibility. Enable `executor` when work is offloaded | – | – |
| **Asynchronous / scheduled tasks** (`ConversationStore.deleteExpired`, hourly) | no | **Micrometer** (Boot's scheduling observation) | `tasks.scheduled.execution` (timer, buckets 10 ms, 100 ms, 1 s, 10 s, 60 s), `.active` (long task timer: runs in progress) | `code.namespace`, `code.function` (one task), `outcome`, `exception`, `error` |
| **Caches** | – | **Not applicable:** no cache in the code. Boot binds cache metrics automatically once a `CacheManager` exists; then add `cache.gets`, `cache.puts`, `cache.evictions`, `cache.size` here | – | – |
| **Resilience4j circuit breaker** (`paymentClient`) | no | **Micrometer**, except the state gauge (custom OTel, section 5) | `resilience4j.circuitbreaker.calls` (timer per attempt, buckets 25 ms … 5 s), `.not.permitted.calls` (counter), **`.failure.rate`** (gauge, new) | `name` (instances), `kind` (fixed set) |
| Circuit breaker: slow calls, buffered calls | no | **Off.** No slow-call threshold configured (the 60 s default never triggers), so `.slow.*` is always 0; `.buffered.calls` is an internal window detail | – | – |
| **Resilience4j retry** | no | **Micrometer** (unchanged) | `resilience4j.retry.calls` (function counter) | `name`, `kind` |
| Rate limiter, bulkhead, time limiter | – | **Not applicable:** the modules come with `resilience4j-spring-boot4`, but no instance exists. Enable `resilience4j.ratelimiter` / `.bulkhead` / `.timelimiter` with the first instance | – | – |
| **Messaging** | – | **Not applicable:** no broker. The agent instruments Kafka/RabbitMQ clients when one is added (OTel owns it) | – | – |
| **Spring Data repositories** | statements as spans only, no JDBC metrics (database semconv opt-in not enabled) | **Micrometer** | `spring.data.repository.invocations` (timer, buckets 2 ms … 1 s) | `repository`, `method` (code), `state`, `exception` (class name) |
| **Spring AI** (order assistant) | no (the agent has OpenAI instrumentation only, not Anthropic) | **Micrometer** (Spring AI observations) | `gen_ai.client.operation` (timer, buckets 0.5 s … 60 s), `.active` (long task timer), `gen_ai.client.token.usage` (counter) | `gen_ai.operation.name`, `gen_ai.system`, `gen_ai.request.model`, `gen_ai.response.model` (configured models), `gen_ai.token.type`, `error` (exception class) |
| **Tomcat** request threads and connections (servlet services) | requests yes (HTTP metrics), the pool serving them no | **Micrometer**, after `server.tomcat.mbeanregistry.enabled=true` (set in the same defaults file) | `tomcat.threads.busy`, `.current`, `.config.max`, `tomcat.connections.current`, `.keepalive.current`, `.config.max` (gauges) | `name` (the connector) |
| Tomcat global request counters, sessions, resource cache | requests yes | **Off:** `tomcat.global.*` duplicates the agent's HTTP metrics, sessions are unused (stateless API), `tomcat.cache.*` is the static-resource cache | – | – |
| Gateway: Reactor Netty connection pool | backend latency yes (`http.client.request.duration`) | **Off:** Spring Cloud Gateway's default pool is elastic (no connection limit), so requests never wait for a connection. Revisit with a fixed pool (`httpclient.pool.metrics=true`) | – | – |
| Gateway route metrics | yes (`http_route` = route id) | **Agent.** `spring.cloud.gateway.requests` off | – | – |

Instrument choice follows the binders, which already pick the right type: monotonic events are counters (function
counters where the library keeps the count), current levels are gauges, durations are timers, and in-flight work is
a long task timer. No distribution summary was needed: no non-time distribution (sizes, batch counts) has a gap.

### 11.2 Histogram boundaries

Explicit buckets only where a quantile or a latency SLO is useful, chosen from the operation's expected range:

| Timer | Boundaries | Why |
|---|---|---|
| `resilience4j.circuitbreaker.calls` | 25, 50, 100, 150, 250, 500 ms, 1, 2.5, 5 s | Simulated provider latency is 20–150 ms (measured p95 0.144 s), a real provider's tail reaches seconds; no time limiter, so up to 5 s |
| `spring.data.repository.invocations` | 2, 5, 10, 25, 50, 100, 250, 500 ms, 1 s | One or two statements on a local pool: low milliseconds (measured p95: order 1.9 ms, product 3.8 ms, user 60 ms including first-call warm-up) |
| `tasks.scheduled.execution` | 10, 100 ms, 1, 10, 60 s | One DELETE per hour (measured 19 ms); coarse, 24 runs a day |
| `gen_ai.client.operation` | 0.5, 1, 2, 5, 10, 20, 30, 60 s | Model calls take seconds; 60 s is the client timeout (`spring.ai.anthropic.timeout`) |

Boot's duration format has no fractions: `2500ms`, not `2.5s` (the context fails to start).

### 11.3 Finding: only SLO boundaries reach the bridge

The bridge creates an OTel histogram with explicit bucket advice from
`DistributionStatisticConfig.getHistogramBuckets(false)` (agent class `HistogramAdviceUtil`). That method returns the
SLO boundaries only. **`percentiles-histogram` has no effect through the bridge**, unlike what section 6 assumed.
Use `management.metrics.distribution.slo.<meter>`. The test registry (`SimpleMeterRegistry`) additionally shows SLO
buckets as `<timer>.histogram` gauges; the bridge doesn't (its `histogram-gauges` option is off), and none reached
Prometheus.

### 11.4 Validation (2026-12-11, all services in containers)

Same setup as section 10.3, with the images rebuilt from this change: 1 registration, 1 failed login, 100 orders
with product reads, and 1 assistant call. Without `ANTHROPIC_API_KEY` the call reached the provider and failed with
401 (503 `ASSISTANT_UNAVAILABLE` to the caller), which exercises the error path. The scheduled cleanup ran once (1
minute after start). Micrometer series per job, from the current instance:

| Job | Section 10 | Now | Added by family |
|---|---|---|---|
| api-gateway | 5 | 5 | – |
| user-service | 5 | 50 | repositories 39 (3 methods), Tomcat 6 |
| order-service | 18 | 90 | Resilience4j calls buckets +18, failure rate 1, repositories 26 (2 methods), Spring AI 12, scheduled task 9, Tomcat 6 |
| product-service | 5 | 24 | repositories 13 (1 method), Tomcat 6 |

Results:
- **Buckets arrive as configured:** `le` = 0.025 … 5 (breaker), 0.002 … 1 (repositories), 0.01 … 60 (scheduled
  task), 0.5 … 60 (Spring AI), each plus `+Inf`. No `*_histogram` series.
- **Tags are bounded as expected:** repositories `OrderRepository.{save,findById}`,
  `UserRepository.{findByEmail,saveAndFlush,existsByEmail}`, `ProductJpaRepository.findByStatus`, all
  `state=SUCCESS`, `exception=None`. Spring AI: `gen_ai_operation_name=chat`, `gen_ai_system=anthropic`,
  `gen_ai_request_model=claude-opus-5-5`, `gen_ai_response_model=none`, `error=UnauthorizedException`. Tomcat:
  `name=http-nio-<port>`.
- **Values are plausible:** Tomcat `threads_config_max` 200, `connections_config_max` 8192, `threads_busy` 2 (user
  service at rest). `resilience4j_circuitbreaker_failure_rate` 5 (%)
  over the window. Breaker p95 0.144 s.
- **Not seen yet**, because the event didn't happen: `gen_ai_client_token_usage_total` (no successful model
  response without an API key), `hikaricp_connections_timeout_total` and
  `resilience4j_circuitbreaker_not_permitted_calls_total` (counters create their series on the first increment,
  section 10.3). `MicrometerMetersTest` covers that they are allowed and have the right buckets.
- **Unchanged:** `resilience4j_circuitbreaker_state` 6 series (one writer), custom `orders_*`/`users_*` metrics, the
  agent's HTTP and pool metrics, traces and logs. No bridge, exporter or Collector errors.
- **Not covered by this run:** the Tomcat gauges under load (only at rest), and a cache, rate limiter, bulkhead or
  broker (none exist).

Follow-ups: dashboards and alerts for the new signals (section 8; e.g. busy/max threads above 80%, repository p95,
token usage), and `executor`, cache and Resilience4j module entries when those components appear.

---

## 12. Ownership review: final matrix, filters and inventory

A review of the combined instrumentation (agent, OTel API, Micrometer through the bridge) for duplicates, units,
temporality, identity and label cardinality, with an inventory before and after under the same traffic. Decision
record: [ADR-0010](adr/0010-metric-ownership-enforced-per-layer.md).

### 12.1 Method

- **Traffic** (through the gateway): 5 users, each with registration, duplicate registration (409), invalid
  registration (400), failed and successful login, profile read with and without a token, 20 orders (create, read,
  every 5th cancelled), 20 catalogue reads, order list, invalid order (400), order without a token (401), another
  user's order (404), unknown order and product (404), unknown route (404). Total: 100 orders, 389 requests. Both runs
  got identical status counts.
- **Runs:** each on freshly recreated containers (same images apart from the change), measured once the hourly
  cleanup's first run (1 minute after start) had been exported. **Active series** = series of the four service jobs
  with a sample after the traffic started (`/api/v1/series`), so earlier containers don't count.
- Prometheus 2.54 stores no type or unit metadata for OTLP-pushed series. Types and units below come from the
  instruments.

### 12.2 Findings

| Requirement | Finding | Action |
|---|---|---|
| HTTP requests counted or timed once | **No Micrometer HTTP meter** exists (`http.server.requests`, `http.client.requests`, `spring.cloud.gateway.requests` and `tomcat.global.*` aren't allow-listed), and each service has one server timer. **But the gateway timed every proxied request twice:** the server timer (`http_route` = route id) and the client timer (`server_address` = the same backend), with identical label sets 1:1: 255 series. Health probes made up 68 server series (17 per service) and inflated request rates | Collector filter (ADR-0010): drop the gateway's `http.client.request.duration`, and `http.server.request.duration` data points with `http.route` `/actuator/…`. Spans unchanged |
| JVM and process: one source | **Agent only:** `jvm.memory.*`, `jvm.gc.duration`, `jvm.thread.count`, `jvm.class.*`, `jvm.cpu.*`. Micrometer's `jvm.*`, `process.*`, `system.*` aren't allow-listed. The agent's experimental runtime telemetry (buffers, file descriptors) stays off. No process metrics are exported: a gap, not a duplicate (section 3) | none |
| Connection pool: no overlap | Agent owns state, pending requests and wait, create and use time (`db_client_connections_*`). Micrometer only `hikaricp.connections.timeout`, which the agent lacks | none |
| Executors instrumented once | Nothing instruments them: Micrometer `executor.*` is off (idle pools, section 11), and the agent's executor instrumentation only propagates context | none |
| Names, units, types consistent | Durations are `_seconds` histograms everywhere, **except the agent's pool timers in milliseconds** (`db_client_connections_*_time_milliseconds`, legacy experimental semconv; see 12.6). Counters end in `_total`. Bridged timers in seconds (`base-time-unit` pinned). No metric name has two writers (`resilience4j_circuitbreaker_state` stays with one) | pinned `otel.instrumentation.micrometer.base-time-unit=s`; pool unit documented |
| Temporality and aggregation compatible | The agent exports **cumulative** (Prometheus 2.x's OTLP receiver drops delta) and **explicit-bucket** histograms (stored as classic `_bucket` series; exponential would need native histograms). Both were defaults, unpinned | pinned `otel.exporter.otlp.metrics.temporality.preference=cumulative` and `.default.histogram.aggregation=explicit_bucket_histogram` |
| Service identity consistent | Identical `service.name` in Prometheus (`job`), Loki (`service_name`) and Tempo (`resource.service.name`): `api-gateway`, `user-service`, `order-service`, `product-service`. The same `service.instance.id` is the Prometheus `instance` and Loki's `service_instance_id`. `deployment_environment_name=local` on metrics and logs (Collector default). `service.version` on all | none |
| No unbounded labels | Across all 1,553 series, the only identifier-shaped value is `instance` (one UUID per process, by design). No user, order, request or trace id, no e-mail, no raw path (`http_route` is the template: `/api/v1/orders/{id}`). Custom meters use constant attributes. `requestId`, `trace_id`, `span_id` are Loki structured metadata, not labels (Loki's indexed labels: `service_name`, `service_instance_id`, `deployment_environment_name`) | test guard: `MicrometerMetersTest.noTagCarriesAnIdentifier` |
| Dashboards, recording rules, alerts | No recording rules exist. The 5 alerts and 8 dashboard queries use `target_info`, `orders_*`, `users_*` and `resilience4j_circuitbreaker_state`, none of which changed | verified after the change (12.5) |

### 12.3 Final ownership matrix

| Area | Owner | Exported as (Prometheus) | Not exported (other source) |
|---|---|---|---|
| HTTP server, per service and per gateway route | Agent | `http_server_request_duration_seconds` (no `/actuator/` routes) | Micrometer `http.server.requests`, `spring.cloud.gateway.requests`, `tomcat.global.*`; probe data points (Collector) |
| HTTP client from a service (JWKS fetch) | Agent | `http_client_request_duration_seconds` (order, product) | Micrometer `http.client.requests` |
| HTTP client from the gateway to services | – (the server timer per route covers it) | – | agent `http.client.request.duration` (Collector filter) |
| JVM memory, GC, threads, classes, CPU | Agent | `jvm_*` | Micrometer `jvm.*`, `process.cpu.*`; agent experimental runtime telemetry |
| Process and OS (files, uptime, load), JVM buffers | – (gap, section 3) | – | Micrometer `process.*`, `system.*`, `jvm.buffer.*` (not allow-listed) |
| Connection pool state, pending, wait/create/use time | Agent | `db_client_connections_*` | Micrometer `hikaricp.*` (except timeout), `jdbc.connections.*` |
| Connection pool timeouts | Micrometer | `hikaricp_connections_timeout_total` | – |
| JDBC statements | Agent | spans only | agent `db.client.operation.duration` (database semconv opt-in not enabled) |
| Repository calls | Micrometer | `spring_data_repository_invocations_seconds_*` | – |
| Executors | – (idle) | – | Micrometer `executor.*` |
| Scheduled tasks | Micrometer | `tasks_scheduled_execution_seconds_*` | – |
| Tomcat request threads and connections | Micrometer | `tomcat_threads_*`, `tomcat_connections_*` | Micrometer `tomcat.sessions.*`, `tomcat.cache.*`, `tomcat.servlet.*` |
| Resilience4j outcomes, failure rate, retries | Micrometer | `resilience4j_circuitbreaker_calls_seconds_*`, `_not_permitted_calls_total`, `_failure_rate`, `resilience4j_retry_calls_total` | Micrometer `.slow.*`, `.buffered.calls` |
| Circuit-breaker state | OTel API (`OrderMetrics`) | `resilience4j_circuitbreaker_state` | Micrometer's identical gauge |
| Spring AI | Micrometer | `gen_ai_client_operation_seconds_*`, `gen_ai_client_token_usage_total` | – |
| Log events by level | Micrometer | `logback_events_total` | – (log records themselves: agent → Loki) |
| Business | OTel API | `orders_*`, `users_*` | – |
| Telemetry pipeline health | Agent SDK | `otlp_exporter_seen_total`, `otlp_exporter_exported_total`, `processedSpans_total`, `processedLogs_total`, `queueSize_ratio` | – |
| Resource / liveness | Prometheus OTLP receiver | `target_info` | – |
| Traces, logs | Agent | Tempo, Loki | Micrometer Tracing (not on the classpath) |

### 12.4 Everything disabled or filtered

| Layer | Mechanism | What |
|---|---|---|
| Micrometer | `management.metrics.enable.all=false` (Boot's `PropertiesMeterFilter`, a `MeterFilter`), allow-list in `libs/common` and the gateway | every Micrometer meter except the 12 allow-listed families (section 11) |
| Agent | not enabled: `otel.instrumentation.runtime-telemetry.emit-experimental-telemetry`, `otel.jmx.target.system`, `otel.semconv-stability.opt-in=database` | experimental JVM/process metrics, JMX-based Tomcat/JVM metrics, statement-level DB metrics and new pool names |
| Spring Cloud Gateway | `spring.cloud.gateway.server.webflux.metrics.enabled` and `httpclient.pool.metrics` left at `false` | gateway route timer, Reactor Netty pool meters |
| Collector | `filter/metric-ownership` (`deploy/otel/collector.yaml`) | the gateway's `http.client.request.duration`; `http.server.request.duration` data points with `http.route` `/actuator/…` |

Settings pinned in `deploy/otel/agent.properties` (all equal to today's defaults, pinned because the pipeline depends
on them): `otel.exporter.otlp.metrics.temporality.preference=cumulative`,
`otel.exporter.otlp.metrics.default.histogram.aggregation=explicit_bucket_histogram`,
`otel.instrumentation.micrometer.base-time-unit=s`. The SDK's per-instrument cardinality limit stays at its default
(2,000, `otel.java.metrics.cardinality.limit`); the largest instrument here has 272 series.

### 12.5 Inventory before and after

Active series per metric family and job, same traffic. Owners as in 12.3.

| Family (Prometheus) | Owner | gateway | user | order | product | Before | After |
|---|---|---|---|---|---|---|---|
| `http_server_request_duration_seconds` | Agent | 289 → 272 | 153 → 136 | 136 → 119 | 51 → 34 | 629 | 561 |
| `http_client_request_duration_seconds` | Agent | 255 → 0 | 0 | 17 | 0 | 272 | 17 |
| `spring_data_repository_invocations_seconds` | Micrometer (bridge) | 0 | 48 | 48 | 24 | 120 | 120 |
| `jvm_gc_duration_seconds` | Agent | 14 | 14 | 14 | 14 | 56 | 56 |
| `db_client_connections_wait_time_milliseconds` | Agent | 0 | 18 | 18 | 18 | 54 | 54 |
| `db_client_connections_create_time_milliseconds` | Agent | 0 | 18 | 18 | 18 | 54 | 54 |
| `db_client_connections_use_time_milliseconds` | Agent | 0 | 18 | 18 | 18 | 54 | 54 |
| `jvm_memory_committed_bytes` | Agent | 8 | 8 | 8 | 8 | 32 | 32 |
| `jvm_memory_used_bytes` | Agent | 8 | 8 | 8 | 8 | 32 | 32 |
| `resilience4j_circuitbreaker_calls_seconds` | Micrometer (bridge) | 0 | 0 | 24 | 0 | 24 | 24 |
| `jvm_thread` | Agent | 5 | 6 | 6 | 6 | 23 | 23 |
| `logback_events` | Micrometer (bridge) | 5 | 5 | 5 | 5 | 20 | 20 |
| `jvm_memory_limit_bytes` | Agent | 5 | 5 | 5 | 5 | 20 | 20 |
| `orders_creation_duration_seconds` | OTel API (custom) | 0 | 0 | 12 | 0 | 12 | 12 |
| `jvm_memory_used_after_last_gc_bytes` | Agent | 3 | 3 | 3 | 3 | 12 | 12 |
| `otlp_exporter_exported` | Agent SDK | 3 | 3 | 3 | 3 | 12 | 12 |
| `otlp_exporter_seen` | Agent SDK | 3 | 3 | 3 | 3 | 12 | 12 |
| `spring_data_repository_invocations_max_seconds` | Micrometer (bridge) | 0 | 4 | 4 | 2 | 10 | 10 |
| `queueSize_ratio` | Agent SDK | 2 | 2 | 2 | 2 | 8 | 8 |
| `tasks_scheduled_execution_seconds` | Micrometer (bridge) | 0 | 0 | 8 | 0 | 8 | 8 |
| `db_client_connections_usage` | Agent | 0 | 2 | 2 | 2 | 6 | 6 |
| `resilience4j_circuitbreaker_state` | OTel API (custom) | 0 | 0 | 6 | 0 | 6 | 6 |
| `jvm_class` | Agent | 1 | 1 | 1 | 1 | 4 | 4 |
| `jvm_cpu_recent_utilization_ratio` | Agent | 1 | 1 | 1 | 1 | 4 | 4 |
| `jvm_class_loaded` | Agent | 1 | 1 | 1 | 1 | 4 | 4 |
| `target_info` | Prometheus (resource) | 1 | 1 | 1 | 1 | 4 | 4 |
| `jvm_cpu` | Agent | 1 | 1 | 1 | 1 | 4 | 4 |
| `processedSpans` | Agent SDK | 1 | 1 | 1 | 1 | 4 | 4 |
| `processedLogs` | Agent SDK | 1 | 1 | 1 | 1 | 4 | 4 |
| `jvm_cpu_time_seconds` | Agent | 1 | 1 | 1 | 1 | 4 | 4 |
| `resilience4j_retry_calls` | Micrometer (bridge) | 0 | 0 | 4 | 0 | 4 | 4 |
| `jvm_class_unloaded` | Agent | 1 | 1 | 1 | 1 | 4 | 4 |
| `tomcat_threads_config_max` | Micrometer (bridge) | 0 | 1 | 1 | 1 | 3 | 3 |
| `db_client_connections_max` | Agent | 0 | 1 | 1 | 1 | 3 | 3 |
| `tomcat_threads_current` | Micrometer (bridge) | 0 | 1 | 1 | 1 | 3 | 3 |
| `tomcat_threads_busy` | Micrometer (bridge) | 0 | 1 | 1 | 1 | 3 | 3 |
| `resilience4j_circuitbreaker_calls_max_seconds` | Micrometer (bridge) | 0 | 0 | 3 | 0 | 3 | 3 |
| `tomcat_connections_keepalive_current` | Micrometer (bridge) | 0 | 1 | 1 | 1 | 3 | 3 |
| `tomcat_connections_current` | Micrometer (bridge) | 0 | 1 | 1 | 1 | 3 | 3 |
| `db_client_connections_idle_min` | Agent | 0 | 1 | 1 | 1 | 3 | 3 |
| `db_client_connections_pending_requests` | Agent | 0 | 1 | 1 | 1 | 3 | 3 |
| `tomcat_connections_config_max` | Micrometer (bridge) | 0 | 1 | 1 | 1 | 3 | 3 |
| `users_logins` | OTel API (custom) | 0 | 2 | 0 | 0 | 2 | 2 |
| `tasks_scheduled_execution_max_seconds` | Micrometer (bridge) | 0 | 0 | 1 | 0 | 1 | 1 |
| `users_registered` | OTel API (custom) | 0 | 1 | 0 | 0 | 1 | 1 |
| `orders_payment_success` | OTel API (custom) | 0 | 0 | 1 | 0 | 1 | 1 |
| `resilience4j_circuitbreaker_failure_rate` | Micrometer (bridge) | 0 | 0 | 1 | 0 | 1 | 1 |
| `orders_created` | OTel API (custom) | 0 | 0 | 1 | 0 | 1 | 1 |
| **Total** | | 609 → 337 | 339 → 322 | 397 → 380 | 208 → 191 | **1553** | **1230** |

By owner: agent 1,277 → 954, Micrometer through the bridge 209 → 209, agent SDK 40 → 40, OTel API (custom) 23 → 23,
`target_info` 4 → 4. **Total 1,553 → 1,230 (−323, −20.8%)**; api-gateway alone 609 → 337 (−45%).

Checked after the change:
- All 5 alert rules `health=ok`; every dashboard and alert expression returns data. The exceptions are the
  failure-rate queries: no order creation failed in either run, so `orders_creation_failures_total` has no series
  yet. That's the same before and after.
- Tempo still has the gateway's client spans and the probe requests (traces in the last 10 minutes: 500+ and 215).
- No Collector errors; the filter is in the metrics pipeline only (traces and logs are untouched).

### 12.6 Remaining volume and known inconsistencies

| Item | Series | Why it stays |
|---|---|---|
| `http_server_request_duration_seconds` | 561 (46%) | The main request signal: route × method × status × 17 buckets. The buckets are the agent's semconv defaults (5 ms–10 s) |
| `db_client_connections_{wait,create,use}_time_milliseconds` | 162 | Agent-owned pool timers in **milliseconds** (the older experimental semconv). Divide by 1,000 in queries. They become `db.client.connection.*` in seconds when the agent defaults to the stable database semconv, or with `otel.semconv-stability.opt-in=database`. That opt-in also changes JDBC span attributes and adds a statement-level duration metric, so it needs its own decision |
| `spring_data_repository_invocations_seconds` | 120 | Per repository method; bounded by the code |
| Micrometer `*_max_seconds` gauges | 14 | The bridge exports Micrometer's time-window max next to each timer. Small, and it shows outliers above the top bucket |
| SDK self-metrics (`processedSpans_total`, `queueSize_ratio`, …) | 40 | The only signal of dropped spans and logs. Their camelCase names come from the SDK |
| Short names from the Prometheus translation | – | `jvm.thread.count`, `jvm.class.count` and `jvm.cpu.count` appear as `jvm_thread`, `jvm_class` and `jvm_cpu` after Prometheus 2.x's OTLP translation. Query them under those names |

Re-run the inventory after an agent, Boot or Prometheus upgrade, or before adding a filter or a Micrometer meter:
the method in 12.1, comparing active series per family.

## 13. Operational integration: dashboard, rules, alerts and end-to-end validation

The framework metrics from sections 11 and 12, now used for operations. Validated on 2026-12-11 with all services in
containers (`compose.app.yml`), plus one host `bootRun`.

### 13.1 What uses them

| Piece | File | Content |
|---|---|---|
| Dashboard | `deploy/grafana/dashboards/runtime-dashboard.json` ("Runtime - Framework metrics", uid `runtime-framework`) | Connection pool (utilization, pending, wait p95, timeouts), request threads and connections, scheduled tasks, payment resilience (attempts and retries by outcome, failure rate against the 50% threshold, open state, rejections, attempt p95), repository p95 and calls by state, ERROR/WARN log events, assistant model calls and tokens |
| Recording rules | `deploy/prometheus/recording-rules.yml` (group `runtime-recording`, 12 rules) | The dashboard's and alerts' expressions, aggregated by `job` (or `name` for Resilience4j). Names follow `level:metric:operations` |
| Alerts | `deploy/prometheus/alerts.yml`, group `runtime` | `DatabaseConnectionTimeouts` (critical, no `for`: every timeout failed a request), `DatabaseConnectionPoolSaturated` (≥ 90% for 5 m), `RequestThreadPoolSaturated` (≥ 90% for 5 m), `ErrorsLogged` (any ERROR event; the logging convention reserves ERROR for things a human must act on) |
| Rule tests | `deploy/prometheus/tests/runtime-rules.test.yml` | promtool unit tests for every rule and alert (README, "Observability checks") |

Deliberately left out:
- **Caches:** there are no caches, so there are no cache-efficiency panels (section 11.1 lists what to add once one exists).
- **Application executors:** nothing runs on Boot's task executors (no `@Async`), so their meters stay off. Tomcat's
  request-thread pool is the executor that serves traffic, and the dashboard shows its utilization.
- **Resilience alerts:** none added. An open breaker already fires `PaymentCircuitBreakerOpen`, and exhausted
  retries show up as failed orders in `HighOrderFailureRate`. A third alert on the same symptom would only page twice.

**Event counts.** Instead of `increase()`, the `:increase5m` rules compute exact differences per series:
`(x - x offset 5m)` for series older than 5 minutes, or `(x unless x offset 5m)` for younger ones. Two reasons:
- `instance` is the per-process `service.instance.id`, so a series never resets, and `increase()` would extrapolate
  (4.8 instead of 4).
- Counters the bridge creates on their first increment start at 1 (section 10.3). `increase()` can't see that first
  event.

### 13.2 Controlled workloads

To drive failures on purpose, two settings and a Compose override:
- **`PAYMENT_FAILURE_RATE`** (`app.payment.failure-rate`, default `0.1`, validated to be within 0..1) sets the
  simulated provider's failure rate. `compose.app.yml` passes it through.
- **Pool size and timeout:** the standard Spring properties `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` and
  `SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT`, set in a throwaway override file passed with an extra `-f`.
- **Backend outage:** `docker compose stop otel-collector`.

Each counter was read before and after a workload, per instance, after a 25 s wait (exports run every 10 s).

| Workload | Expected | Observed |
|---|---|---|
| A. 5 users × 20 orders, mixed requests (389), default 10% failures | created = paid = 201s; breaker attempts = orders + declines; HTTP counted once per hop | 100 × 201. `orders_created` 100, `orders_payment_success` 100. Breaker `successful` 100, `failed` 6. Retry: `successful_without_retry` 95, `successful_with_retry` 5. 6 WARN events (one per decline). Gateway and order-service each counted 100 × 201, 5 × 400, 5 × 401. `findByIdAndCustomerId` 129 (= 100 gets + 20 cancels + 4 foreign + 5 unknown) |
| B. 10 orders at failure rate 1.0 | orders 1–3: 3 failed attempts each → 502. Order 4: the 10th failure opens the breaker, its last 2 attempts are rejected → 503. Orders 5–10: 3 rejections each → 503 | 3 × 502, 7 × 503. Breaker `failed` exactly 10, `not_permitted` exactly 20, retry `failed_with_retry` 10, `orders_creation_failures` 10, `failure_rate` 100. `PaymentCircuitBreakerOpen` fired after its 1 minute, and the rejection rule read 20 |
| C1. 40 concurrent orders, pool of 3, 250 ms connection timeout | timeouts = HTTP 500s = ERROR events | 3 × 201, 37 × 500. `hikaricp_connections_timeout_total` 37, ERROR events 37. `DatabaseConnectionTimeouts` and `ErrorsLogged` fired with "37" in their descriptions. Connection wait p95 0.49 s |
| C2. 6 clients for 45 s, same pool | pool saturated, callers waiting | usage ratio 1.0 for the whole minute, up to 4 pending, 6 busy request threads (= the clients) |
| D1. Collector stopped, 2 × 60 orders | requests unaffected | all 201. p50 125 ms (134 ms with the Collector up), p95 within the usual range (payment retries). Export errors only on the agent's stdout |
| D2. Collector stopped for 4 minutes, continuous orders | requests unaffected, memory bounded, outage visible | 1,588 × 201, 2 × 502 (failures on all 3 attempts, 0.1³ ≈ 1.6 expected). p50 70–146 ms per batch of 30. No restart or OOM kill, memory flat. `ServiceDown` fired for all 4 jobs and resolved once the Collector was back. Afterwards `orders_created_total` was exactly 1,971, the number of order requests that instance had received across both outages |
| E. order-service on the host (`bootRun`, port 18082, failure rate 0.5) next to the container, 20 orders | same job, own instance, same meters | `job="order-service"`, own `instance`, no `container_id`. 5 × 201, 15 × 503: 5 failed attempts in the first 10 opened the breaker. Breaker `successful` 5, `failed` 5; retry `failed_with_retry` 15 = the 503s. Pool, Tomcat and HTTP metrics present |

### 13.3 Verification results

| Check | Result |
|---|---|
| OTel business metrics correct | Workloads A, B and E: `orders_*` match the HTTP outcomes exactly. Unchanged code (`OrderMetrics`) |
| Micrometer metrics reach Prometheus | Every allow-listed family present, with the exact counts above. 183 of 1,181 active raw series |
| Tracing and trace-log correlation | A request with a known `X-Request-Id`: Loki returned its log line with a `trace_id`. Tempo's trace for that id had 12 spans: one server span per service, one gateway client span, one `payment authorize` span per attempt, JDBC/Hibernate/Spring Data spans. Only agent and OTel-API scopes, no repeated span ids |
| No duplicate tracing | TraceQL over the last hour: no trace with more than one root server span per service (any of the 4), no order-service trace with two server spans |
| No duplicate metric export | One `instance` per job in the active window. `jvm_memory_used_bytes` carries only the agent's labels (`jvm_memory_type`, `jvm_memory_pool_name`), not Micrometer's (`area`, `id`). No `http_server_requests_*`, `hikaricp_connections_active`, `executor_*` or `jvm_gc_pause_*`. Prometheus 2.54's OTLP receiver drops scope names, so producers are told apart by name and label set |
| Bounded cardinality | 1,181 raw series in a 60 s window after all workloads (section 12.5: 1,230 under its traffic mix). New series came only from bounded values: status codes 500/502/503 and Resilience4j `kind`s. The identifier check flags only `target_info`'s `container_id` and `host_name`, one per process like `instance`. Recording rules add 51 series |
| Host and container execution | Workload E: same identity scheme and meters from `bootRun` |
| Backend unavailability | Workload D: processing unaffected, memory flat. The agent's exporters queue in bounded buffers and drop beyond them |
| Dashboards | All 21 runtime and 8 orders queries return data over the validation window, except "Assistant tokens" (no model call was made; the series appears with the first successful response). Grafana ran a panel query through the provisioned datasource (status 200) |
| Rules | `promtool check rules` and `promtool test rules` pass. All 16 rules `health=ok` in Prometheus |

Tests added:
- `ResilienceMetricsTest` (order-service): breaker and retry meters count exactly 10 failed, 2 rejected and 4
  `failed_with_retry` for 4 payments at failure rate 1.0, with production's settings.
- `SimulatedPaymentClientTest`: rates 0 and 1, range check.
- The promtool tests above.

### 13.4 Limitations

- **Gauges miss sub-second bursts.** Pool usage, pending requests and busy threads are sampled at export time
  (every 10 s). A 1-second burst (C1) peaked at 0.33 usage and 0 pending in Prometheus, while 37 requests timed out.
  The wait-time histogram and the timeout counter capture such bursts. The saturation alerts are for sustained load.
- **Pool exhaustion isn't an order failure.** The 37 requests in C1 failed while opening the transaction, before an
  order existed, so `orders_creation_failures` and `HighOrderFailureRate` don't see them. `DatabaseConnectionTimeouts`
  and `ErrorsLogged` do.
- **Flyway needs at least 3 connections at startup.** With a pool of 2, order-service didn't start: Flyway timed out
  waiting for a second connection.
- **Old instances linger for 5 minutes.** Pushed series get no staleness markers, so after a restart the previous
  instance's gauges stay visible until Prometheus' lookback expires. The job-level ratios then include the old
  instance's last values (both numerator and denominator), and `max by (name)` panels can show an old failure rate.
- **Telemetry during an outage is partly lost.** Spans and logs beyond the agent's bounded queues are dropped (the
  agent's ERROR lines name the counts). Metrics are cumulative, so counters resume with correct totals and only the
  gap is missing. An outage longer than about 3 minutes fires `ServiceDown` for every job: read that as "pipeline
  broken", as its description says.
- **A service's first 5 minutes** include its startup log events, so an ERROR at startup fires `ErrorsLogged`
  (intended).
- **Not driven live:** `DatabaseConnectionPoolSaturated` and `RequestThreadPoolSaturated` (5 minutes of saturation)
  and the assistant panels. promtool tests cover the two alerts. The bucket configuration of `gen_ai.client.*` was
  checked with a probe timer in section 11.
- **Memory:** every service container runs close to its `mem_limit` (heap at 75% of the container). Usage stayed
  flat throughout, including the outage, and nothing restarted.
