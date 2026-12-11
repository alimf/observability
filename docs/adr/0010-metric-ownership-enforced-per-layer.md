# ADR-0010: One owner per metric, enforced where each source can be switched off

- Status: Accepted
- Date: 2026-12-11
- Related: ADR-0009, [`instrumentation-strategy.md`](../instrumentation-strategy.md) §12

## Context

Metrics come from three sources: the OpenTelemetry agent's instrumentation, our OTel API meters, and Micrometer
meters exported through the agent's bridge (ADR-0009). An inventory under representative traffic (strategy §12) found
no Micrometer duplicate left, but it found two kinds of agent volume that aren't needed:

- The gateway times every proxied request twice: once as a server request (per route) and once as a client request
  (per backend), with the same requests 1:1. That is 255 of 1,553 active series.
- Health probes are recorded as HTTP server requests in every service (68 series) and inflate request rates.

The agent can't drop these at the source. It has no per-metric or per-route switch: metric views need the full
declarative configuration, and disabling the Netty client instrumentation would also remove the client spans and
`traceparent` propagation.

## Decision

Each metric has one owner, and duplicates are removed at the layer where that source can be switched off:

1. **Micrometer:** Boot's `management.metrics.enable.*` allow-list (ADR-0009). A meter that isn't allowed is never
   created.
2. **Agent instrumentation:** an instrumentation that would only add duplicates stays off. Today these are the
   experimental runtime telemetry, JMX metric insight and the database semconv opt-in.
3. **Collector:** a `filter/metric-ownership` processor in the metrics pipeline drops agent metrics that can't be
   switched off without losing traces. Today that is the gateway's `http.client.request.duration`, and
   `http.server.request.duration` data points whose `http.route` starts with `/actuator/`.

We also pin the exporter settings the Prometheus OTLP path depends on (cumulative temporality, explicit-bucket
histograms, seconds for bridged timers) in `deploy/otel/agent.properties`.

## Consequences

- 20.8% fewer active series under the same traffic (1,553 → 1,230), with no change to traces, logs, alerts or the
  dashboard.
- Request rates no longer include probes. Gateway questions are answered from its server timer per route. Backend
  latency comes from each service's own server timer.
- Harder: a dashboard can't use the gateway's client timer or probe latency from Prometheus. Probes are still traced.
  Dropping data in the Collector applies to every metrics backend behind it, which is intended: it's an ownership
  rule, not a Prometheus optimisation.
- The filter list must stay short and documented (strategy §12.4). A new filter needs the same justification: the
  data is a duplicate or not traffic, and it can't be switched off at the source.

## Alternatives considered

- **Disable the gateway's Reactor Netty client instrumentation:** this removes the duplicate timer, but also the
  client spans and context propagation to the services, so it breaks traces.
- **Agent metric views (declarative configuration):** a supported way to drop instruments in the SDK. It replaces
  the whole properties-based agent configuration with a YAML model, which is too broad a change for two filters.
- **Prometheus `metric_relabel_configs`:** they don't apply to OTLP-pushed metrics, and they would tie the
  ownership rule to one backend.
- **Keep everything and exclude it in queries:** every dashboard and alert would have to repeat the exclusions, and
  the series would still cost storage.
