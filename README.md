# Observability Sample

![Java](https://img.shields.io/badge/Java-27-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F)
![Spring Cloud](https://img.shields.io/badge/Spring%20Cloud-2026.0.0-6DB33F)
![Spring AI](https://img.shields.io/badge/Spring%20AI-2.1.0-6DB33F)
![OpenTelemetry](https://img.shields.io/badge/OpenTelemetry-OTLP-425CC7)

A small microservice system (**API gateway**, **user service**, **order service**) built to exercise a complete local
observability stack: **traces, metrics and logs** via OpenTelemetry → Tempo, Prometheus, Loki → Grafana and Alertmanager.

Payment is simulated (10% declines by default, 20–150 ms latency), so failures, retries and circuit-breaker trips really happen
and show up in the dashboards.

## Contents

- [Quick start](#quick-start)
- [Architecture](#architecture)
- [Tech stack](#tech-stack)
- [API](#api)
- [Observability](#observability)
- [Configuration](#configuration)
- [Container images](#container-images)
- [Testing](#testing)
- [Troubleshooting](#troubleshooting)
- [Roadmap](#roadmap)

---

## Quick start

**Prerequisites:** Docker (with Compose) and JDK 27.

**1. Start the infrastructure** (Postgres + observability stack):

```bash
docker compose up -d
```

**2. Start the services**, each in its own terminal (or, instead, run everything in containers, see
[Container images](#container-images)):

```bash
./gradlew :services:user-service:bootRun    # http://localhost:8081
./gradlew :services:order-service:bootRun   # http://localhost:8082
./gradlew :services:product-service:bootRun # http://localhost:8083 (product catalogue, optional)
./gradlew :services:api-gateway:bootRun     # http://localhost:8080  ← call this one
```

**3. Try it out:**

```bash
# Register
curl -s -X POST localhost:8080/api/v1/users -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"correct-horse-battery","displayName":"Ada"}'

# Log in and keep the token
TOKEN=$(curl -s -X POST localhost:8080/api/v1/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"correct-horse-battery"}' | jq -r .access_token)

# Create an order
curl -i -X POST localhost:8080/api/v1/orders -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"amount": 42.00}'
```

**4. Ask the AI assistant** (needs `ANTHROPIC_API_KEY` set for the order service):

```bash
# First message starts a conversation; the reply includes its conversationId
CONV=$(curl -s -X POST localhost:8080/api/v1/chat -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"message": "What did I order?"}' | tee /dev/stderr | jq -r .conversationId)

# Follow-up in the same conversation: the assistant remembers the earlier turns
curl -s -X POST localhost:8080/api/v1/chat -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d "{\"message\": \"Was it paid?\", \"conversationId\": \"$CONV\"}"
```

**5. Open Grafana** at <http://localhost:3000> and look at the orders dashboard, traces and logs.

> [!TIP]
> Prefer clicking to curl? The [`http/`](http/README.md) folder has ready-to-run requests for every service
> (IntelliJ HTTP Client), with the login token and ids passed along automatically.

### Local URLs

| Tool            | URL                                                                     |
|-----------------|-------------------------------------------------------------------------|
| API gateway     | <http://localhost:8080>                                                 |
| Grafana         | <http://localhost:3000> (anonymous viewer)                              |
| Prometheus      | <http://localhost:9090>                                                 |
| Alertmanager    | <http://localhost:9093>                                                 |
| Tempo query API | <http://localhost:3200>                                                 |
| OTel Collector  | OTLP `:4318` (HTTP) · health <http://localhost:13133>                     |
| Loki API        | <http://localhost:3100> (curl, logcli)                                  |
| Postgres        | `localhost:5432`                                                        |

All ports are bound to `127.0.0.1`, so they're reachable from this machine only. The containers talk to each other
by service name on separate Docker networks (`docs/dockerization.md`, section 4.5).

> [!NOTE]
> Without configured keys, the user service generates **temporary JWT keys** at startup, so tokens stop working after
> it restarts. Set `JWT_PRIVATE_KEY` / `JWT_PUBLIC_KEY` for stable keys (see [Configuration](#configuration)).

---

## Architecture

```
                         ┌────────────────────┐
  client ──────────────► │ api-gateway :8080  │  routing, X-Request-Id, timeouts
                         └─────────┬──────────┘
              /api/v1/auth, /users │            │ /api/v1/orders
                         ┌─────────▼────────┐  ┌▼──────────────────┐
                         │ user-service     │  │ order-service     │
                         │ :8081            │  │ :8082             │
                         │ register, login, │  │ create/get/list/  │
                         │ issues JWTs      │  │ update own orders │
                         └───┬──────────┬───┘  └───┬───────────────┘
                   user_db ◄─┘          │          └─► order_db
                                        │ GET /.well-known/jwks.json (public keys)
                                        └───────────► verified locally by order-service
```

| Module                   | What it does                                                                           |
|--------------------------|----------------------------------------------------------------------------------------|
| `services/api-gateway`   | Single entry point. Routes requests by path (Spring Cloud Gateway, reactive).          |
| `services/user-service`  | Registration, login, profile. The **only** service that issues tokens.                 |
| `services/order-service` | Orders, the simulated payment client and the AI order assistant (Spring AI + Claude).  |
| `services/product-service` | Catalogue & Pricing: products with their price and lifecycle (categories and price history come later). OpenAPI docs at <http://localhost:8083/swagger-ui.html>. See [service boundaries](docs/architecture/service-boundaries.md). |
| `libs/common`            | Shared plumbing for servlet services: request logging, error format, JWT security.     |

### Key design decisions

| Decision                         | Why                                                                                              |
|----------------------------------|--------------------------------------------------------------------------------------------------|
| **Database per service**         | `user_db` and `order_db` with separate login roles. No service reads another's tables.           |
| **Stateless RS256 JWTs**         | Services verify tokens via cached public keys (JWKS), so no per-request call to the user service. |
| **User comes from the token**    | Never from the request body. Someone else's order returns `404`, so IDs can't be probed.         |
| **Zero trust behind the gateway**| The gateway only routes; every service enforces authentication itself.                           |
| **Standard error format**        | RFC 9457 `application/problem+json` with `code`, `timestamp`, and `errors` for validation.       |

---

## Tech stack

| Area           | Technology                                                                |
|----------------|---------------------------------------------------------------------------|
| Language       | Java 27                                                                   |
| Framework      | Spring Boot 4.2.0, Spring Cloud 2026.0.0 (Gateway), Spring AI 2.1.0 (BOM) |
| Security       | Spring Security OAuth2 resource server (JWT)                              |
| Data           | PostgreSQL 16, Spring Data JPA, Flyway                                    |
| Resilience     | Resilience4j (retry + circuit breaker)                                    |
| Telemetry      | OpenTelemetry API, Java agent, Collector                                  |
| Backends       | Tempo (traces), Prometheus (metrics), Loki (logs), Grafana, Alertmanager  |
| Build          | Gradle (wrapper included), Lombok                                         |

---

## API

All calls go through the gateway: `http://localhost:8080/api/v1`

| Method  | Path           | Auth   | Description                                                   |
|---------|----------------|--------|---------------------------------------------------------------|
| `POST`  | `/users`       | public | Register. `201` + `Location`; `409` if the email is taken.    |
| `POST`  | `/auth/login`  | public | Exchange email + password for a bearer token.                 |
| `GET`   | `/users/me`    | bearer | The caller's profile.                                         |
| `POST`  | `/orders`      | bearer | Create an order. `201` + `Location`.                          |
| `GET`   | `/orders`      | bearer | Caller's orders, newest first. `?page=0&size=20` (max 100).   |
| `GET`   | `/orders/{id}` | bearer | One of the caller's orders.                                   |
| `PATCH` | `/orders/{id}` | bearer | `{"status": "CANCELLED"}`; `409` if it can't be cancelled.    |
| `GET`   | `/products`    | public | Browse sellable products, by name. `?page=0&size=20` (max 100). Admins see all and may filter `?status=DRAFT`. |
| `GET`   | `/products/{id}` | public | One sellable product (admins: any product); `404` otherwise.   |
| `POST`  | `/products`    | admin  | Create a product as `DRAFT`: `{"sku", "name", "description"?, "price"?: {"amount", "currency"}}`. `201` + `Location`; `409` if the SKU was ever used. |
| `PATCH` | `/products/{id}` | admin | Change `name`, `description`, `price`, and/or move to `status` `ACTIVE`, `INACTIVE` or `ARCHIVED`; `409` if the lifecycle doesn't allow it. |
| `POST`  | `/chat`        | bearer | Ask the AI assistant about **your** orders. `{"message", "conversationId"?}` → `{"conversationId", "reply"}`; send `conversationId` back to continue. `404` unknown conversation, `409` conversation full. |

**Status codes**

| Code  | Meaning                                       |
|-------|-----------------------------------------------|
| `400` | Validation error                              |
| `401` | Missing or invalid token                      |
| `403` | Admin role required (product changes)         |
| `404` | Unknown order, or an order you don't own; unknown product, or one customers can't see |
| `409` | Conflict (email taken, can't cancel, conversation full, SKU taken, product lifecycle, concurrent change) |
| `422` | Well-formed but breaks a business rule (product SKU format, price decimals, currency) |
| `502` | Payment declined                              |
| `503` | Payment circuit breaker is open, or the AI assistant is unavailable |

---

## Observability

```
services ──(OTel Java agent, OTLP)──► OTel Collector ──┬──► Tempo       (traces)
                                                       ├──► Prometheus  (metrics) ──► Alertmanager
                                                       └──► Loki        (logs)
                                                                 └──── all visible in Grafana
```

- **Apps only use the OpenTelemetry API.** The Java agent (attached by `bootRun`) exports everything over OTLP.
- **Only the Collector knows the backends** (`deploy/otel/collector.yaml`). To switch a backend, edit its exporters.
- **One owner per metric** ([ADR-0010](docs/adr/0010-metric-ownership-enforced-per-layer.md)). The Collector drops the gateway's duplicate HTTP client timer and health-probe HTTP data points; the full ownership matrix and series inventory are in [`docs/instrumentation-strategy.md`](docs/instrumentation-strategy.md) §12.
- **One request = one trace + one `X-Request-Id`** across gateway and services. Every log line in Loki has a `trace_id`.
- **Metrics are pushed, not scraped.** Prometheus `job` = service name (`api-gateway`, `user-service`, `order-service`, `product-service`). Prometheus scrapes only the Collector's own pipeline metrics (`otel-collector:8888`, job `otel-collector`) and the host's node_exporter.
- **Same telemetry on the host and in containers.** Only the OTLP address differs (`localhost:4318` vs `otel-collector:4318`). Logs go to stdout (ECS JSON with `trace_id`, rotated by Docker) and to Loki over OTLP, never both into Loki. Run each service in **one** mode at a time: a `bootRun` on a port a container already publishes still starts and splits the traffic. Details: [`docs/dockerization.md`](docs/dockerization.md) §4.7.

| Type           | Names                                                                                                                          |
|----------------|--------------------------------------------------------------------------------------------------------------------------------|
| Custom metrics | `orders.created`, `orders.creation.failures`, `orders.payment.success`, `orders.creation.duration`, `resilience4j.circuitbreaker.state`, `users.registered`, `users.logins{outcome}` |
| HTTP metrics   | OTel semantic conventions, e.g. `http_server_request_duration_seconds_*`                                                       |
| Micrometer (via the agent's bridge, allow-listed, [ADR-0009](docs/adr/0009-micrometer-meters-through-the-otel-agent-bridge.md)) | `logback_events_total{level}`, `hikaricp_connections_timeout_total`, `resilience4j_circuitbreaker_calls_seconds_*`, `resilience4j_circuitbreaker_not_permitted_calls_total`, `resilience4j_circuitbreaker_failure_rate`, `resilience4j_retry_calls_total`, `spring_data_repository_invocations_seconds_*`, `tasks_scheduled_execution_seconds_*`, `gen_ai_client_operation_seconds_*`, `gen_ai_client_token_usage_total`, `tomcat_threads_*`, `tomcat_connections_*` |
| Recording rules | `deploy/prometheus/recording-rules.yml`: pool utilization, pending and wait p95, timeouts, request-thread utilization, Resilience4j and repository rates and p95, log events (`job:…`, `name:…`) |
| Alerts         | `ServiceDown`, `HighLoginFailureRate`, `HighOrderFailureRate`, `HighOrderCreationLatencyP99`, `PaymentCircuitBreakerOpen`; framework level: `DatabaseConnectionTimeouts`, `DatabaseConnectionPoolSaturated`, `RequestThreadPoolSaturated`, `ErrorsLogged`; pipeline: `TelemetryDataLost` |
| Dashboards     | *Orders - Observability* (business metrics) and *Runtime - Framework metrics* (connection pool, request threads, scheduled tasks, payment resilience, repositories, logs, assistant, telemetry pipeline), folder *Observability* |

Framework metrics, rules and alerts were validated end to end with controlled workloads: forced payment failures,
an exhausted connection pool, the Collector stopped for 4 minutes, and host and container runs. Results and
limitations (for example, 10 s gauges miss sub-second bursts) are in
[`docs/instrumentation-strategy.md`](docs/instrumentation-strategy.md) §13. To reproduce a failure on purpose, set
`PAYMENT_FAILURE_RATE=1.0` for order-service: after 10 failed attempts the circuit breaker opens.

> [!TIP]
> Alertmanager has no receiver configured. Add one in `deploy/alertmanager/alertmanager.yml` to get notifications.

> [!WARNING]
> `/actuator/**` is unauthenticated. Don't expose these ports to an untrusted network.

---

## Configuration

Each service reads `src/main/resources/application.yaml`, where every environment-specific setting is a variable with
a host default. Nothing needs to be set to run locally. To change values, copy [`.env.example`](.env.example) to
`.env` (git-ignored) and edit it. Compose reads `.env` by itself; for `bootRun`, export it into your shell first:

```bash
cp .env.example .env
set -a; source .env; set +a
./gradlew :services:user-service:bootRun
```

| Variable                                       | Used by     | Default                                              |
|------------------------------------------------|-------------|------------------------------------------------------|
| `DB_HOST` / `DB_PORT`                          | user, order, product | `localhost` / `5432`                        |
| `USER_DB_PASSWORD` / `ORDER_DB_PASSWORD` / `PRODUCT_DB_PASSWORD` | Compose and each service | role name (`user_service`, ...). `postgres-init` sets the role password from it, and the service logs in with it |
| `DB_USERNAME` / `DB_PASSWORD`                  | user, order, product | role name. Per process: overrides the variables above for one service |
| `SPRING_DATASOURCE_URL`                        | user, order, product | built from `DB_HOST`/`DB_PORT`; overrides the whole JDBC URL |
| `API_GATEWAY_HTTP_PORT` / `USER_SERVICE_HTTP_PORT` / `ORDER_SERVICE_HTTP_PORT` / `PRODUCT_SERVICE_HTTP_PORT` | each service; the service ports also feed the default URLs below | `8080` / `8081` / `8082` / `8083` |
| `POSTGRES_ADMIN_PASSWORD`                      | Compose     | `observability` (admin account; applied only when the volume is created) |
| `GRAFANA_ADMIN_USER` / `GRAFANA_ADMIN_PASSWORD` | Compose    | `admin` / `admin`                                    |
| `JWT_PRIVATE_KEY` / `JWT_PUBLIC_KEY`           | user        | empty → temporary dev keys                           |
| `JWT_ISSUER` / `JWT_AUDIENCE` ⚠️ must match     | user, order, product | `http://localhost:8081` / `observability-api` |
| `USER_SERVICE_JWKS_URI`                        | order, product | `http://localhost:${USER_SERVICE_HTTP_PORT}/.well-known/jwks.json` |
| `USER_SERVICE_URL` / `ORDER_SERVICE_URL` / `PRODUCT_SERVICE_URL` | gateway | `http://localhost:${<SERVICE>_HTTP_PORT}` |
| `ANTHROPIC_API_KEY`                            | order       | empty → `/chat` returns `503`                        |
| `ASSISTANT_MODEL` / `ASSISTANT_EFFORT`         | order       | `claude-opus-5-5` / `low`                            |
| `ASSISTANT_CONVERSATION_TTL`                   | order       | `7d` (conversations are deleted after this; max 50 messages each) |
| `PAYMENT_FAILURE_RATE`                         | order       | `0.1` (share of simulated payment attempts that fail; `1.0` opens the circuit breaker) |
| `APP_ENVIRONMENT`                              | all         | `local` (ECS log field `service.environment`)        |
| `OTEL_EXPORTER_OTLP_ENDPOINT`, any `OTEL_*`    | all         | `http://localhost:4318`, sample everything           |

Any other Spring property can be set the standard way too (`SERVER_PORT`, `LOGGING_LEVEL_ORG_ALIM=DEBUG`, ...).
Don't put per-process variables (`SERVER_PORT`, `DB_PASSWORD`, `OTEL_SERVICE_NAME`) into a shared `.env`: they would
apply to every service started from that shell. Never commit `.env`, keys or other secrets (`.env*`, `secrets/` and
`*.pem` are git-ignored).

------------------------------------------------|-------------|------------------------------------------------------|
| `DB_USERNAME` / `DB_PASSWORD`                  | user, order, product | `user_service` / `order_service` / `product_service` (role name = password) |
| `USER_DB_PASSWORD` / `ORDER_DB_PASSWORD` / `PRODUCT_DB_PASSWORD` | Compose | `user_service` / `order_service` / `product_service`; must equal each service's `DB_PASSWORD` |
| `POSTGRES_ADMIN_PASSWORD`                      | Compose     | `observability` (admin account; applied only when the volume is created) |
| `JWT_PRIVATE_KEY` / `JWT_PUBLIC_KEY`           | user        | empty → temporary dev keys                           |
| `JWT_ISSUER` / `JWT_AUDIENCE` ⚠️ must match     | user, order, product | `http://localhost:8081` / `observability-api` |
| `USER_SERVICE_JWKS_URI`                        | order, product | `http://localhost:8081/.well-known/jwks.json`     |
| `USER_SERVICE_URL` / `ORDER_SERVICE_URL`       | gateway     | `http://localhost:8081` / `http://localhost:8082`    |
| `PRODUCT_SERVICE_URL`                          | gateway     | `http://localhost:8083`                              |
| `ANTHROPIC_API_KEY`                            | order       | empty → `/chat` returns `503`                        |
| `ASSISTANT_MODEL` / `ASSISTANT_EFFORT`         | order       | `claude-opus-5-5` / `low`                            |
| `ASSISTANT_CONVERSATION_TTL`                   | order       | `7d` (conversations are deleted after this; max 50 messages each) |
| `PAYMENT_FAILURE_RATE`                         | order       | `0.1` (share of simulated payment attempts that fail; `1.0` opens the circuit breaker) |
| `OTEL_EXPORTER_OTLP_ENDPOINT`, any `OTEL_*`    | all         | `http://localhost:4318`, sample everything           |

---

## Container images

One `Dockerfile` builds any service, and `compose.app.yml` runs all four in Compose next to the infrastructure.
Plain `docker compose up -d` still starts the infrastructure only. Details: `docs/dockerization.md`.

```bash
# Everything in containers: build the images from source and start infrastructure + services
docker compose -f docker-compose.yml -f compose.app.yml up -d --build
docker compose -f docker-compose.yml -f compose.app.yml down        # stop; data volumes are kept

# Use an image built elsewhere: an immutable reference per service, no local build
USER_SERVICE_IMAGE=registry.example.com/user-service@sha256:<digest> \
  docker compose -f docker-compose.yml -f compose.app.yml up -d --no-build
```

To wait until everything is actually ready, add `--wait`. It returns once every health check passes (the services'
readiness includes their database) and fails instead of hanging:

```bash
docker compose -f docker-compose.yml -f compose.app.yml up -d --build --wait --wait-timeout 300
```

The services use the same ports as `bootRun`, so stop the host-run ones first (or stop single containers and run
those services on the host). Put `COMPOSE_FILE=docker-compose.yml:compose.app.yml` in `.env` to drop the `-f` flags.
Inside Compose the services reach Postgres, each other and the Collector by service name. The variables in
[Configuration](#configuration) that aren't addresses (JWT, assistant, sampling, passwords) apply to them too.

Single images:

```bash
# Build from source (Gradle runs inside the build; nothing needed on the host but Docker)
docker build --build-arg SERVICE=user-service -t observability/user-service:local .

# Or package a jar built beforehand (CI): same runtime image
./gradlew :services:user-service:dockerArtifacts
docker build --build-arg SERVICE=user-service --build-arg ARTIFACTS=prebuilt \
  --build-context prebuilt=services/user-service/build/docker -t observability/user-service:local .

# Run it against the Compose infrastructure
docker run --rm -p 8081:8081 --read-only --tmpfs /tmp \
  -e DB_HOST=host.docker.internal \
  -e OTEL_EXPORTER_OTLP_ENDPOINT=http://host.docker.internal:4318 \
  observability/user-service:local
```

The image runs as a non-root user with the OpenTelemetry agent attached (`OTEL_SERVICE_NAME` = the service name).
Configure it with the variables above. Set JVM options with `JAVA_TOOL_OPTIONS`; that replaces the default
`-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError`. To change the base images, see the comment at the top of the
`Dockerfile`.

---

## Testing

```bash
./gradlew test       # run all tests
./gradlew build      # compile + test everything
```

Most tests use an in-memory H2 database, so **no Docker is needed** for them. product-service's persistence tests run
against a real PostgreSQL through Testcontainers. With Docker running they execute; without Docker they're skipped.

> [!NOTE]
> A test `application.yaml` fully **replaces** the main one, so any setting a test needs must be repeated there.

### Observability checks

The Prometheus rules have promtool unit tests (`deploy/prometheus/tests/`). They need only Docker, no running stack:

```bash
docker run --rm --entrypoint promtool -v "$PWD/deploy/prometheus:/p:ro" prom/prometheus:v2.54.1 \
  check rules /p/alerts.yml /p/recording-rules.yml
docker run --rm --entrypoint promtool -v "$PWD/deploy/prometheus:/p:ro" prom/prometheus:v2.54.1 \
  test rules /p/tests/runtime-rules.test.yml /p/tests/telemetry-rules.test.yml
```

In Gradle, `MicrometerMetersTest` (each service) checks which meters exist, their buckets and that no tag carries an
identifier. order-service's `ResilienceMetricsTest` checks that the Resilience4j meters count controlled failures
exactly.

---

## Troubleshooting

**Clean build** — the first thing to try when the build fails for no obvious reason:

```bash
./gradlew --stop                               # stop Gradle daemons (may hold an old JDK/classpath)
./gradlew clean build --refresh-dependencies   # rebuild from scratch, re-download dependencies
```

| Problem                                                    | Fix                                                                  |
|------------------------------------------------------------|----------------------------------------------------------------------|
| `Unsupported class file major version 71`                  | A Gradle older than 9.8 (stale daemon or a global `gradle`) on JDK 27. Use `./gradlew`; run `./gradlew --stop`, then build again. |
| Build fails, error unclear                                 | Re-run with `--stacktrace` (or `--info` for full logs).              |
| Not sure which task to run                                 | `./gradlew tasks` or `./gradlew help --task <task>`                  |
| `role "order_service" does not exist` / database missing   | Run `docker compose up -d` again: `postgres-init` creates them (keeps data). Check `docker compose logs postgres-init`. |
| `password authentication failed` for a service role       | The password `postgres-init` set (`USER_DB_PASSWORD`, ...) and the one the service uses differ: `DB_PASSWORD` set for the service, or `.env` not exported into the `bootRun` shell. Align them and re-run `docker compose up -d`. |
| Tokens rejected after restarting user service              | Temporary keys changed. Log in again, or set `JWT_*_KEY` variables.  |
| `/chat` returns `503 ASSISTANT_UNAVAILABLE`                | Set `ANTHROPIC_API_KEY` before `bootRun`; the log line names the cause. |
| Is Loki / the Collector up?                                | `curl localhost:3100/ready` · `curl localhost:13133`                 |

---

## Roadmap

Not included yet — typical next steps:

- [ ] Refresh tokens, logout / revocation
- [ ] Login rate limiting or lockout
- [ ] Service discovery (routes are static URLs today)
- [ ] Container images and Compose entries for the services
- [ ] `Idempotency-Key` for order creation
- [ ] Event-driven integration (outbox + broker)
