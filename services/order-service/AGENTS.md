# order-service (:8082)

Owns orders and the order assistant. Package root `org.alim.order`; database `order_db` / schema `order_schema`.

## Domain and API

- `OrderController` (`/api/v1/orders`): POST create, GET list (paged, newest first), GET by id, PATCH
  `{status: CANCELLED}`. The customer is always the token subject (`CreateOrderRequest` has no customer field).
  Lookups use `findByIdAndCustomerId`, so other users' orders are `404`.
- Lifecycle `CREATED → PAID | FAILED`, and `→ CANCELLED` unless already `CANCELLED`/`FAILED`. Transitions are
  methods on `Order`. A new transition is a new entity method plus a `switch` case in `OrderService.update`, and an
  invalid one throws `OrderStateException` (409).
- `OrderService.create` saves `CREATED` → `PaymentClient.authorize` → `PAID`/`FAILED`, and records metrics and
  timing around the payment call.
- **Known transaction caveat:** the package-private `@Transactional` helpers (`createPendingOrder`, `markPaid`,
  `markFailed`) are self-invoked, so their annotations have no effect. Everything runs in `create()`'s single
  transaction, which rolls back when the payment exception is rethrown, so `FAILED` orders are never persisted. Don't
  "fix" this as a side effect of another change. It needs its own decision (e.g. a separate bean or
  `TransactionTemplate`) and a test.
- Deliberately no Spring Data REST dependency: it would auto-export repositories and bypass ownership checks.

## Payment and resilience

- `SimulatedPaymentClient` (10% decline by default, `app.payment.failure-rate` / `PAYMENT_FAILURE_RATE` for
  controlled workloads; 20–150 ms latency) is `@Retry` + `@CircuitBreaker` named `paymentClient`
  (`resilience4j.*.instances.paymentClient`) and `@WithSpan` (one `payment authorize` span per attempt). The
  instance name is used by alerts and dashboards, so don't rename it.
- Outbound calls go behind an interface in `service` (`PaymentClient`) so tests can mock them. Every new outbound
  dependency gets timeouts, a named Resilience4j instance in `application.yaml`, a span, and an error mapping in
  `OrderExceptionHandler` (upstream failure `502`, circuit open `503`).

## Metrics (`observability.OrderMetrics`)

`orders.created`, `orders.creation.failures`, `orders.payment.success`, `orders.creation.duration` (s histogram),
and the gauge `resilience4j.circuitbreaker.state{name,state}` read from `CircuitBreakerRegistry`. All of them are
referenced in `deploy/prometheus/alerts.yml` and `deploy/grafana/dashboards/orders-dashboard.json`.

Library Micrometer meters are exported through the agent's bridge (ADR-0009; ownership per family in
`docs/instrumentation-strategy.md` §11): Resilience4j for `paymentClient` (`resilience4j_circuitbreaker_calls_seconds_*`
with buckets, `_not_permitted_calls_total`, `_failure_rate`, `resilience4j_retry_calls_total`), the conversation
cleanup (`tasks_scheduled_execution_seconds_*`), the assistant's model calls (`gen_ai_client_operation_seconds_*`,
`gen_ai_client_token_usage_total`), plus repositories, Tomcat and log events like every servlet service.
Resilience4j's `resilience4j.circuitbreaker.state` gauge stays disabled, because `OrderMetrics`' gauge has the same
name and labels. `MicrometerMetersTest` checks which meters exist and their buckets; `ResilienceMetricsTest` checks
that they count controlled failures exactly. The runtime dashboard, recording rules and `runtime` alerts read them
(strategy §13).

## Auth

Resource server only: validates RS256 tokens from user-service via `USER_SERVICE_JWKS_URI` (`jwk-set-uri`), plus
`issuer-uri`/`audiences` as claim checks (no OIDC discovery). Uses the default `SecurityFilterChain` from
`libs/common`.

## Order assistant (`assistant` package, `POST /api/v1/chat`)

- `ChatController` → `OrderAssistant`: Spring AI `ChatClient` on Anthropic (`app.assistant.model/max-tokens/effort`,
  key from `ANTHROPIC_API_KEY`).
- Tools are `OrderAssistantTools`, built per request and bound to the token subject. They are **read-only** and
  follow the same ownership rule. A new tool must take no user id from the model, go through `OrderService`, and
  never mutate state without an explicit product decision.
- Don't set temperature/top-p/top-k or disable thinking: current Claude models reject them (400).
- Refusals (`FILTERED`) get a fixed reply. SDK errors → 503 `ASSISTANT_UNAVAILABLE`. Details are logged, not returned.
- Memory: `ConversationStore` on the Spring AI **Session API** (JDBC; `AI_SESSION*` tables from Flyway `V1.002`,
  Spring AI schema init off). `ChatMemory`/`MessageChatMemoryAdvisor` are deprecated in 2.1, so don't use them. The
  session's `principalName` is the customer id (foreign/expired → 404).
- Conversations are append-only, plain user/assistant text. Never replay thinking blocks, trim old turns, or edit the
  system prompt/tools mid-conversation: Claude binds thinking blocks to the exact prior conversation (possible 400).
  Long conversations hit `max-turns` (409) instead of being trimmed.
- Tests mock `OrderAssistant` / `ChatModel`. Never call the real API.

## Tests

- `OrderControllerTest` mocks `PaymentClient` (`@MockitoBean`) because the real one fails at random.
- `JwtVerificationTest` exercises real signature/issuer/audience checks against a local JWKS server. Extend it
  when changing token validation.
