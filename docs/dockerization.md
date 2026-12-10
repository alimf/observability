# Dockerization: assessment and plan

**Status:** Proposed (2026-12-10). Section 4 is the plan and section 5 lists the decisions to confirm.

**Progress:** step 0 of the [implementation plan](#6-implementation-plan) (externalized configuration, `.env.example`,
ignore rules) is done. Sections 1–3 describe the state *before* it; where that changed, the text says so. No Dockerfile
and no container services exist yet.
Once they are accepted, the ones that constrain future work (image build, compose profiles) should become ADRs
(see `docs/adr/README.md`).

**Goal:** run the four Spring Boot services in containers next to the existing observability stack, with the same
telemetry, and **keep the current workflow unchanged**: `docker compose up -d` starts the infrastructure only, and
the services still run on the host with `./gradlew :services:<name>:bootRun`.

Contents:

1. [Current state](#1-current-state)
2. [Findings](#2-findings) (hardcoded addresses, environment, ports, writable paths, database, telemetry)
3. [Compatibility issues](#3-containerization-and-architecture-compatibility-issues)
4. [Proposed container architecture](#4-proposed-container-architecture)
5. [Implementation decisions](#5-implementation-decisions)
6. [Implementation plan](#6-implementation-plan)
7. [Out of scope](#7-out-of-scope)

---

## 1. Current state

### 1.1 Build

| Item | Value | Where |
|---|---|---|
| Build tool | Gradle wrapper **9.7.1**, multi-project (`libs:common`, `services:*`) | `gradle/wrapper/gradle-wrapper.properties`, `settings.gradle` |
| Java | Toolchain **JDK 27**, `options.release = 27` | root `build.gradle` |
| Framework | Spring Boot **4.2.0** (Framework 7.1, Jackson 3), Spring Cloud 2026.0.0, Spring AI 2.1.0 | root `build.gradle` |
| Artifact | Spring Boot executable jar per service (`bootJar`) | Boot plugin, `services/*` |
| Toolchain resolution | Local JDK installations only. There is no foojay resolver plugin, so Gradle doesn't download JDKs | `settings.gradle` |
| Tests | JUnit 5. H2 in PostgreSQL mode; product-service also has Testcontainers (PostgreSQL 16), skipped without Docker | `.claude/rules/testing.md` |
| Telemetry SDK | OpenTelemetry Java agent **2.34.0**, resolved by the `otelAgent` Gradle configuration and attached by `bootRun` only | root `build.gradle` |

`bootRun` adds `-javaagent:<agent jar>`, `-Dotel.javaagent.configuration-file=deploy/otel/agent.properties` and sets
`OTEL_SERVICE_NAME=<Gradle project name>`. **A plain `java -jar` run gets none of these**: no telemetry, and no
`service.name`.

### 1.2 Runtime topology today

```mermaid
flowchart LR
    subgraph host["Host (bootRun, JDK 27)"]
        gw["api-gateway :8080<br/>(WebFlux, Netty)"]
        us["user-service :8081"]
        os["order-service :8082"]
        ps["product-service :8083"]
    end
    subgraph compose["docker compose (infrastructure only)"]
        pg[("postgres :5432<br/>user_db, order_db, product_db")]
        init["postgres-init<br/>(one-shot)"]
        col["otel-collector :4317/:4318"]
        prom["prometheus :9090"]
        am["alertmanager :9093"]
        tempo["tempo :3200"]
        loki["loki :3100"]
        graf["grafana :3000"]
    end
    gw --> us & os & ps
    os & ps -. "JWKS (lazy)" .-> us
    us & os & ps --> pg
    init --> pg
    gw & us & os & ps -- "OTLP http :4318<br/>traces, metrics, logs" --> col
    col --> tempo & prom & loki
    prom --> am
    graf --> prom & tempo & loki
    os -. "HTTPS (optional)" .-> claude["Anthropic API"]
```

### 1.3 Services

| Service | Port | Stack | Database | Calls out to |
|---|---|---|---|---|
| `api-gateway` | 8080 | Spring Cloud Gateway server-webflux (Netty). Doesn't use `libs/common` | none | user, order, product service |
| `user-service` | 8081 | Servlet (Tomcat), JPA, Flyway, issues RS256 JWTs | `user_db` / `user_schema` | none |
| `order-service` | 8082 | Servlet, JPA, Flyway, Resilience4j, Spring AI (Anthropic), JDBC session memory | `order_db` / `order_schema` | user-service JWKS; Anthropic API (only for `/api/v1/chat`) |
| `product-service` | 8083 | Servlet, JPA, Flyway, springdoc OpenAPI | `product_db` / `product_schema` | user-service JWKS |

All four expose `/actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` (probes enabled) and
`/actuator/info`, and have `spring.lifecycle.timeout-per-shutdown-phase: 30s`. Boot 4 shuts down gracefully by
default.

### 1.4 Infrastructure (`docker-compose.yml`)

| Service | Image | Host port | State |
|---|---|---|---|
| `postgres` | `postgres:16-alpine` | `5432` (all interfaces) | volume `postgres-data`, healthcheck `pg_isready` |
| `postgres-init` | `postgres:16-alpine` | none | one-shot, runs `deploy/postgres/init-databases.sql` on every `up` (idempotent) |
| `otel-collector` | `otel/opentelemetry-collector-contrib:0.116.1` | `4317`, `4318`, `127.0.0.1:13133` | stateless, memory limit 512m, no Compose healthcheck (distroless) |
| `prometheus` | `prom/prometheus:v2.54.1` | `9090` | volume `prometheus-data`; OTLP receiver via `--enable-feature=otlp-write-receiver` |
| `alertmanager` | `prom/alertmanager:v0.27.0` | `9093` | receiver intentionally empty |
| `tempo-init` + `tempo` | `grafana/tempo:2.6.1` | `3200` | volume `tempo-data` (chowned to UID 10001 by `tempo-init`) |
| `loki` | `grafana/loki:3.7.9` | `127.0.0.1:3100` | volume `loki-data`, memory limit 1g, no healthcheck (distroless) |
| `grafana` | `grafana/grafana:11.2.0` | `3000` | provisioned read-only from `deploy/grafana`, anonymous Viewer |

Every image has **arm64 and amd64** variants (checked with `docker manifest inspect`), so the stack runs natively
on Apple Silicon and on x86 CI runners.

---

## 2. Findings

### 2.1 Hardcoded `localhost` addresses and environment-specific settings

Each of these is correct on the host and wrong inside a container, where `localhost` is the container itself.

| Setting | Current value | Overridable today? | Container value |
|---|---|---|---|
| `spring.datasource.url` (user, order, product) | `jdbc:postgresql://localhost:5432/<db>?currentSchema=<schema>` | **Only as a whole URL** (`SPRING_DATASOURCE_URL`, relaxed binding); no host/port variable | `jdbc:postgresql://postgres:5432/<db>?currentSchema=<schema>` |
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` (order, product) | `${USER_SERVICE_JWKS_URI:http://localhost:8081/.well-known/jwks.json}` | yes | `http://user-service:8081/.well-known/jwks.json` |
| Gateway routes | `${USER_SERVICE_URL:http://localhost:8081}`, `${ORDER_SERVICE_URL:…8082}`, `${PRODUCT_SERVICE_URL:…8083}` | yes | `http://user-service:8081`, ... |
| OTLP endpoint | `otel.exporter.otlp.endpoint=http://localhost:4318` in `deploy/otel/agent.properties` | yes (`OTEL_EXPORTER_OTLP_ENDPOINT`) | `http://otel-collector:4318` |
| `service.name` | `OTEL_SERVICE_NAME` set by `bootRun` only | yes (env var) | must be set per container (see 2.6) |
| `deployment.environment.name` | `local` (agent properties, collector default) | yes (`OTEL_RESOURCE_ATTRIBUTES`) | `local` for Compose (unchanged) |
| JWT issuer | `${JWT_ISSUER:http://localhost:8081}` | yes | **Keep as is.** The issuer is only compared with the token's `iss` claim; it is never fetched, because `jwk-set-uri` is set. Changing it means changing it in every service at once (root AGENTS.md, "JWT contract"). |
| Prometheus scrape job `macbook` | `host.docker.internal:9100` (node_exporter on the developer's machine) | no | Machine-specific; the target is simply down without a host node_exporter. Unrelated to the services. |

The JDBC URLs were the only real gap. **Done (step 0):** they are now
`jdbc:postgresql://${DB_HOST:localhost}:${DB_PORT:5432}/<db>?currentSchema=<schema>`, the ports are
`<SERVICE>_HTTP_PORT` variables, and the default gateway and JWKS URLs follow those ports. The host defaults are
unchanged (D7).

### 2.2 Ports

| Port | Who | Notes |
|---|---|---|
| 8080 | api-gateway | the public entry point |
| 8081, 8082, 8083 | user, order, product service | called directly by the `direct` environment in `http/`, and by Swagger UI at `:8083/swagger-ui.html` |
| 5432 | postgres | published on all interfaces with dev passwords |
| 4317 / 4318 | collector OTLP gRPC / HTTP | host-run services push to `localhost:4318` |
| 13133 | collector health (loopback only) | |
| 9090, 9093, 3200, 3100, 3000 | Prometheus, Alertmanager, Tempo, Loki (loopback), Grafana | |

Host-run and containerized services use the **same ports**, so the two modes can't run the same service at the
same time. That's why the containers go into an opt-in profile (decision D2).

### 2.3 Environment variables

| Variable | Services | Default | Container notes |
|---|---|---|---|
| `DB_HOST`, `DB_PORT` (step 0) | user, order, product | `localhost`, `5432` | `postgres`, `5432` in containers |
| `USER/ORDER/PRODUCT_DB_PASSWORD` (step 0: read by the services too) | Compose `postgres-init` and each service | role names | one value sets the role password and the service's login |
| `DB_USERNAME`, `DB_PASSWORD` | user, order, product | role name | per process; overrides the variable above |
| `SPRING_DATASOURCE_URL` | user, order, product | built from `DB_HOST`/`DB_PORT` | optional: overrides the whole URL |
| `API_GATEWAY_HTTP_PORT`, `USER/ORDER/PRODUCT_SERVICE_HTTP_PORT` (step 0) | each service | `8080`–`8083` | not `<SERVICE>_PORT`: Kubernetes sets `<SERVICE>_PORT=tcp://...` for every Service |
| `GRAFANA_ADMIN_USER`, `GRAFANA_ADMIN_PASSWORD` (step 0) | Compose | `admin`, `admin` | |
| `JWT_PRIVATE_KEY`, `JWT_PUBLIC_KEY` | user | empty = ephemeral key pair per start | see 2.7 |
| `JWT_ISSUER`, `JWT_AUDIENCE` | user, order, product | `http://localhost:8081`, `observability-api` | must be identical everywhere |
| `USER_SERVICE_JWKS_URI` | order, product | `localhost:${USER_SERVICE_HTTP_PORT}` | **required** in containers |
| `USER_SERVICE_URL`, `ORDER_SERVICE_URL`, `PRODUCT_SERVICE_URL` | gateway | `localhost:${<SERVICE>_HTTP_PORT}` | **required** in containers |
| `ANTHROPIC_API_KEY` | order | empty (chat answers `503 ASSISTANT_UNAVAILABLE`) | secret: pass through from the host, never bake into an image |
| `ASSISTANT_MODEL`, `ASSISTANT_EFFORT`, `ASSISTANT_CONVERSATION_TTL` | order | `claude-opus-5-5`, `low`, `7d` | optional |
| `APP_ENVIRONMENT` | all | `local` | ECS log field `service.environment` |
| `SPRINGDOC_API_DOCS_ENABLED`, `SPRINGDOC_SWAGGER_UI_ENABLED` | product | enabled | optional |
| `OTEL_SERVICE_NAME`, `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_RESOURCE_ATTRIBUTES`, `OTEL_TRACES_SAMPLER(_ARG)` | all (agent) | see `agent.properties` | first two **required** in containers |
| `POSTGRES_ADMIN_PASSWORD` | Compose | `observability` | already used |

`.env` wasn't in `.gitignore`, although Compose reads `.env` automatically. **Done (step 0):** `.env`, `.env.*`
(except `.env.example`), `secrets/`, `*.pem`, `*.key`, `*.p12` and `*.jks` are ignored, and `.env.example` documents
every variable with non-secret defaults.

### 2.4 Writable directories

The services write no files of their own. Logs go to stdout only (ECS JSON), and there is no `logging.file`. The
only writes are framework and JVM temporary files under `java.io.tmpdir` (`/tmp`):

| Path | Written by |
|---|---|
| `/tmp/tomcat.<port>.*`, `/tmp/tomcat-docbase.*` | embedded Tomcat (user, order, product): work dir, multipart uploads |
| `/tmp/` (native library extraction) | Netty in the gateway, when it loads its native epoll transport |
| `/tmp/hsperfdata_<user>` | JVM performance data (`jcmd`, `jstat`) |

So the root filesystem can be **read-only with a `tmpfs` at `/tmp`**. The infrastructure's state is already in
named volumes (`postgres-data`, `prometheus-data`, `tempo-data`, `loki-data`). Grafana keeps its database inside
the container, which is acceptable because everything in it is provisioned.

### 2.5 Database initialization and migrations

- **Roles and databases:** created by `postgres-init` (admin account, `psql` with `-v` passwords) on every `up`.
  The script is idempotent and resets role passwords, so it also repairs volumes created before it existed. It does
  **not** create schemas.
- **Schemas and tables:** each service runs **Flyway at startup**, as owner of its own database
  (`create-schemas: true`, `default-schema: <service>_schema`, migrations `V1.NNN__*.sql`). Hibernate then
  **validates** the mapping (`ddl-auto: validate`), so a service whose migrations didn't run fails at startup.
- **Ordering requirement:** a service may only start after `postgres-init` has **completed successfully**. Otherwise
  the login fails (role missing) or the database is missing. On the host, people take care of this by hand ("start
  compose first"). In Compose it becomes
  `depends_on: postgres-init: condition: service_completed_successfully`.
- **Multiple replicas:** Flyway holds a PostgreSQL advisory lock while migrating, so concurrent starts are safe.
- **order-service** also needs its Spring AI session tables. They come from its Flyway `V1.002`, not from Spring AI
  (`initialize-schema: never`), so there's nothing extra to do.
- **Connections:** four services × HikariCP default 10 = up to 40 connections, well below PostgreSQL's default 100.

### 2.6 Metrics, logging and tracing

| Signal | How it works today | What changes in a container |
|---|---|---|
| Traces | OTel agent auto-instrumentation (HTTP server/client, JDBC, Spring) → OTLP → collector → Tempo. 100% sampling | Only the endpoint (`OTEL_EXPORTER_OTLP_ENDPOINT`) |
| Metrics | Agent (JVM, Hikari, HTTP) + custom meters through the OTel API (`orders.*`, `users.*`, Resilience4j `paymentClient`), **pushed** every 10s → collector → Prometheus OTLP receiver. No scraping of the services | Nothing. Prometheus `job` = `service.name`, so **`OTEL_SERVICE_NAME` must be the Gradle project name** (`api-gateway`, `user-service`, `order-service`, `product-service`), or the `ServiceDown` alert (`absent_over_time(target_info{job=...})`) and the dashboards break |
| Logs | ECS JSON on stdout (`StructuredLogEncoder`), plus the agent's Logback appender → OTLP → Loki with `trace_id`/`span_id`/`requestId` as structured metadata | Logs still also go to stdout (`docker compose logs`). **Don't** add a Docker log driver for Loki, or every line is ingested twice |
| Correlation | `X-Request-Id` (gateway `RequestIdFilter`, `libs/common` `RequestLoggingFilter`) and W3C `traceparent` (agent) | none |
| Health | Actuator liveness/readiness groups | used for Compose healthchecks (see D9) |

Points to watch:

- **`service.instance.id`** is generated by the agent at every start, so each container restart is a new Prometheus
  `instance`. That's expected with pushed metrics and needs no change.
- **Don't use `/actuator/health` for container health in order-service:** `management.health.circuitbreakers` is on,
  so an open `paymentClient` breaker (a payment outage) would turn the whole health DOWN, and the container would be
  restarted for a downstream problem. Use the `liveness` and `readiness` groups, which contain only the application
  state.
- The containers' own resource usage (CPU throttling, memory) isn't collected. The agent's JVM metrics are visible,
  but container metrics would need cAdvisor (PLAN.md item 6). Out of scope here.

### 2.7 Security-relevant settings

- **JWT keys:** without `JWT_PRIVATE_KEY`/`JWT_PUBLIC_KEY`, user-service makes a new RSA key pair at every start
  and logs a warning. In containers that means every user-service restart logs everyone out, and user-service can't
  run as more than one replica. That is fine for local Compose, as it is for `bootRun` today. Anything beyond local
  development must provide the keys as secrets.
- **Secrets in images:** none today, and the plan keeps it that way. `ANTHROPIC_API_KEY`, JWT keys and DB passwords
  come from the environment at runtime.
- **Root:** the `eclipse-temurin` images run as root by default (checked: `uid=0`). The services need no privileges
  and listen on ports above 1024.
- Dev-only exposure already present: PostgreSQL on all interfaces with default passwords, and Grafana anonymous
  viewer with the default admin. These are unchanged and acceptable for local use only.

---

## 3. Containerization and architecture compatibility issues

| # | Issue | Impact | Resolution |
|---|---|---|---|
| C1 | **Gradle 9.7.1 can't run on JDK 27.** On JDK 27, the build fails with `Unsupported class file major version 71` while compiling the build scripts. On JDK 21 it works and still compiles with the JDK 27 toolchain (seen on this machine, where `JAVA_HOME` points to JDK 27) | A builder image with only JDK 27 can't run the build | The builder stage runs Gradle on **JDK 21** and gives it **JDK 27** as a toolchain (`org.gradle.java.installations.paths`), see D4. Also affects developers whose `JAVA_HOME` is 27; a follow-up could pin `org.gradle.java.home` or upgrade Gradle once it supports 27 |
| C2 | **No foojay toolchain resolver**, so Gradle can't download JDK 27 by itself | Same as C1 | The builder image installs the JDK itself |
| C3 | **The OTel agent is attached only by `bootRun`** | A `java -jar` container has no telemetry and no `service.name` | Put the agent jar and `agent.properties` into the image. The jar is copied from the `otelAgent` configuration by a small Gradle task, so the version stays defined in one place (D5) |
| C4 | **Apple Silicon (arm64) development, amd64 CI/servers** | Cross-building with QEMU runs Gradle under emulation, which is slow and sometimes fragile | The builder stage runs on the **build platform** (`--platform=$BUILDPLATFORM`): bytecode doesn't depend on the CPU, so the jar is built once natively, and only the runtime stage is per target platform. Every infrastructure image and `eclipse-temurin:27-jre` exist for arm64 and amd64 |
| C5 | **Netty native transport** in the gateway is glibc-based | On musl (Alpine) it falls back to NIO or needs extra libraries | Use the glibc (Ubuntu) Temurin JRE, not `-alpine` (D3) |
| C6 | **Runtime image has no `curl`/`wget`** (`eclipse-temurin:27-jre`, Ubuntu 26.04: checked) | Usual HTTP healthchecks don't work | Use a `bash` `/dev/tcp` probe of the readiness endpoint. `bash` is in the image, and installing `curl` would only add attack surface (D9) |
| C7 | **Same ports in both modes** | A containerized service and its host-run twin can't both run | Containers are opt-in (Compose profile) and replace their host counterparts (D2) |
| C8 | **Startup ordering** (`postgres-init` must finish first; order/product need user-service only lazily) | Flyway/login failures on a fresh volume | `depends_on` with `service_completed_successfully` for `postgres-init`. No hard dependency on user-service: JWKS is fetched on the first authenticated request |
| C9 | **Shutdown:** Docker's default stop timeout (10s) is shorter than the 30s graceful shutdown phase | In-flight requests are killed with SIGKILL | `stop_grace_period: 40s`, an exec-form `ENTRYPOINT` so the JVM receives SIGTERM, and `init: true` to reap child processes (D10) |
| C10 | **Container memory** | The JVM sizes its heap from the container limit; without a limit it may assume the whole Docker VM | Set `mem_limit` per service and `-XX:MaxRAMPercentage=75` (D10) |
| C11 | **Testcontainers tests inside `docker build`** would need Docker-in-Docker | Image builds would fail or be slow | The image build runs `bootJar` only; tests stay in `./gradlew build` on the host/CI (D6) |
| C12 | **Large build context** (`build/`, `.gradle/`, `.idea/`, `prompts/`) | Slow builds, cache misses | Add a `.dockerignore` |
| C13 | Doc/config drift seen during the inspection, not blocking: `collector.yaml` and root AGENTS.md mention `--web.enable-otlp-receiver` (the Prometheus 3 flag), but Compose runs Prometheus 2.54.1 with `--enable-feature=otlp-write-receiver`, which is correct for 2.x. The Loki comment in `docker-compose.yml` says Prometheus scrapes Loki's `/metrics`, but `prometheus.yml` has no such job | Misleading docs | Fix the comments in a separate small change |

---

## 4. Proposed container architecture

### 4.1 Overview

```mermaid
flowchart LR
    dev["Developer / http/*.http"] -- ":8080" --> gw
    subgraph net["Compose network 'default'"]
        subgraph apps["profile: apps (opt-in)"]
            gw["api-gateway"]
            us["user-service"]
            os["order-service"]
            ps["product-service"]
        end
        subgraph infra["no profile (unchanged, always started)"]
            pg[("postgres")]
            init["postgres-init"]
            col["otel-collector"]
            prom["prometheus"] --> am["alertmanager"]
            tempo["tempo"]
            loki["loki"]
            graf["grafana"]
        end
    end
    gw -- "http://user-service:8081 ..." --> us & os & ps
    os & ps -. "http://user-service:8081/.well-known/jwks.json" .-> us
    us & os & ps -- "jdbc:postgresql://postgres:5432" --> pg
    init -- "completed" --> us & os & ps
    gw & us & os & ps -- "http://otel-collector:4318" --> col
    col --> tempo & prom & loki
```

Two ways of working, both supported:

| Mode | Command | Services run |
|---|---|---|
| **Host (unchanged, default)** | `docker compose up -d`, then `./gradlew :services:<name>:bootRun` | on the host, as today |
| **Containers** | `docker compose --profile apps up -d --build` | in Compose, next to the infrastructure |
| **Mixed** (e.g. debug one service on the host) | `docker compose --profile apps up -d`, `docker compose stop order-service`, start it with `bootRun`, and point the gateway to the host: `ORDER_SERVICE_URL=http://host.docker.internal:8082` | all but one in containers |

Nothing changes for the host mode: the services in the `apps` profile don't start without `--profile apps`, and
none of the existing services or files changes behaviour.

### 4.2 Image (one Dockerfile for all four services)

A single multi-stage `Dockerfile` at the repository root, with the service as a build argument
(`--build-arg SERVICE=order-service`). The build context must be the root, because every service needs the root
build, `libs/common` and the wrapper.

```dockerfile
# Sketch, to be finalized during implementation.
# syntax=docker/dockerfile:1

# 1. Build once, natively, on the build machine's platform (bytecode doesn't depend on the CPU).
#    Both JDKs must be the build platform's: a plain COPY --from=<image> would pull the target platform's JDK.
FROM --platform=$BUILDPLATFORM eclipse-temurin:27-jdk AS jdk27
FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk AS build
COPY --from=jdk27 /opt/java/openjdk /opt/jdk-27
WORKDIR /workspace
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
COPY libs libs
COPY services services
ARG SERVICE
# Gradle runs on JDK 21 (it can't run on 27) and compiles with the JDK 27 toolchain.
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon \
      -Porg.gradle.java.installations.paths=/opt/jdk-27 \
      -Porg.gradle.java.installations.auto-detect=false \
      :services:${SERVICE}:bootJar :services:${SERVICE}:copyOtelAgent
# Split the jar into layers (dependencies change less often than the application).
RUN java_jar=$(ls services/${SERVICE}/build/libs/*.jar | grep -v plain) && \
    /opt/jdk-27/bin/java -Djarmode=tools -jar "$java_jar" extract --layers --launcher --destination /extracted

# 2. Runtime, per target platform.
FROM eclipse-temurin:27-jre
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
ARG SERVICE
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
COPY --from=build /workspace/services/${SERVICE}/build/otel/opentelemetry-javaagent.jar /app/otel/
COPY deploy/otel/agent.properties /app/otel/agent.properties
USER 10001:10001
ENV OTEL_SERVICE_NAME=${SERVICE} \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-javaagent:/app/otel/opentelemetry-javaagent.jar", \
            "-Dotel.javaagent.configuration-file=/app/otel/agent.properties", \
            "org.springframework.boot.loader.launch.JarLauncher"]
```

Properties of this image:

- **No secrets and no environment-specific values baked in.** `agent.properties` keeps `localhost:4318` as the
  default; Compose overrides it with `OTEL_EXPORTER_OTLP_ENDPOINT`. The same image works in any environment.
- **`OTEL_SERVICE_NAME` defaults to the build argument**, i.e. the Gradle project name, which the alerts and
  dashboards depend on.
- **Non-root** (UID 10001), JRE only, Ubuntu-based (glibc), multi-arch (`docker buildx build --platform
  linux/amd64,linux/arm64`).
- **Layered**, so a code change rebuilds only the `application` layer.
- **Gradle cache mount** (BuildKit), so repeated builds don't download dependencies again.

### 4.3 Compose additions (profile `apps`)

Sketch of one service; the others follow the same pattern. Shared settings go into an `x-app` YAML anchor.

```yaml
x-app: &app
  profiles: [ apps ]
  init: true
  read_only: true
  tmpfs: [ /tmp ]
  stop_grace_period: 40s
  restart: unless-stopped
  environment: &app-env
    OTEL_EXPORTER_OTLP_ENDPOINT: http://otel-collector:4318
    APP_ENVIRONMENT: local
  depends_on: &app-deps
    otel-collector:
      condition: service_started

services:
  order-service:
    <<: *app
    build: { context: ., args: { SERVICE: order-service } }
    image: observability/order-service:local
    environment:
      <<: *app-env
      DB_HOST: postgres
      ORDER_DB_PASSWORD: ${ORDER_DB_PASSWORD:-order_service}
      USER_SERVICE_JWKS_URI: http://user-service:8081/.well-known/jwks.json
      ANTHROPIC_API_KEY: ${ANTHROPIC_API_KEY:-}
    ports: [ "127.0.0.1:8082:8082" ]
    mem_limit: 768m
    depends_on:
      <<: *app-deps
      postgres-init:
        condition: service_completed_successfully
    healthcheck:
      test: [ "CMD", "bash", "-c",
              "exec 3<>/dev/tcp/127.0.0.1/8082 && printf 'GET /actuator/health/readiness HTTP/1.0\\r\\n\\r\\n' >&3 && grep -q '\"UP\"' <&3" ]
      interval: 10s
      timeout: 3s
      start_period: 60s
      retries: 3
```

| Service | Extra environment | `depends_on` | Host port | `mem_limit` |
|---|---|---|---|---|
| user-service | `DB_HOST=postgres`, `USER_DB_PASSWORD`, optional `JWT_PRIVATE_KEY`/`JWT_PUBLIC_KEY` | `postgres-init` completed | `127.0.0.1:8081` | 512m |
| order-service | `DB_HOST=postgres`, `ORDER_DB_PASSWORD`, `USER_SERVICE_JWKS_URI`, `ANTHROPIC_API_KEY` | `postgres-init` completed | `127.0.0.1:8082` | 768m (Spring AI) |
| product-service | `DB_HOST=postgres`, `PRODUCT_DB_PASSWORD`, `USER_SERVICE_JWKS_URI` | `postgres-init` completed | `127.0.0.1:8083` | 512m |
| api-gateway | `USER_SERVICE_URL`, `ORDER_SERVICE_URL`, `PRODUCT_SERVICE_URL` (`http://<service>:<port>`) | the three services `service_healthy` | `8080` | 384m |

Everything not listed keeps its default, so behaviour matches a host run: same ports inside the containers, the
same `JWT_ISSUER`/`JWT_AUDIENCE`, the same `deployment.environment.name=local`. Tokens issued by a containerized
user-service and by a host-run one look the same, except for the signing key.

### 4.4 What stays exactly as it is

- `docker compose up -d` (no profile) starts the same infrastructure as today, nothing more.
- `bootRun`, `deploy/otel/agent.properties`, every `application.yaml` and their defaults.
- The `http/` environments: `gateway` (`:8080`) and `direct` (`:8081`–`:8083`) work against either mode, because
  the containers publish the same ports.
- Grafana dashboards, alerts and Loki queries: same `service.name`, same metric names.

---

## 5. Implementation decisions

Proposed; confirm before implementation. "Alternatives" lists what was considered and why it wasn't chosen.

| # | Decision | Rationale | Alternatives |
|---|---|---|---|
| D1 | **Containerize the four services; keep the infrastructure definitions as they are** | They already work and are versioned; only the services are missing | Rewrite the stack (e.g. Helm/k8s) now: out of scope |
| D2 | **Same `docker-compose.yml`, services in an opt-in `apps` profile** | `docker compose up -d` is unchanged; one file shows the whole system; profiles are built into Compose | Separate `compose.apps.yaml` with `include`/`-f`: more commands to remember, but a fine fallback if the file gets too long |
| D3 | **Base image `eclipse-temurin:27-jre`** (Ubuntu, glibc), not Alpine or distroless | JDK 27 is available for arm64 and amd64; glibc for Netty's native transport; `bash` for healthchecks. A custom `jlink` runtime can come later | `27-jre-alpine` (musl, Netty caveat); distroless Java (images trail JDK releases and have no shell for healthchecks); Paketo buildpacks via `bootBuildImage` (less control over the agent, JDK 27 support uncertain); Jib (new plugin, needs approval) |
| D4 | **Multi-stage Dockerfile, builder on JDK 21 with a JDK 27 toolchain, on `$BUILDPLATFORM`** | Works around C1/C2 without changing the build; native-speed builds for any target platform | Build the jar on the host and `COPY` it (simpler, but the image is no longer reproducible from source); upgrade Gradle (not yet possible for 27) |
| D5 | **Bake the OTel agent and `agent.properties` into the image; copy the agent from the `otelAgent` Gradle configuration** | One place for the agent version (root `build.gradle`); the same telemetry as `bootRun`; the endpoint is overridden by env | Download the agent in the Dockerfile (second copy of the version, needs a checksum); `JAVA_TOOL_OPTIONS` agent mounted from the host (image no longer self-contained) |
| D6 | **The image build doesn't run tests** | Tests run in `./gradlew build` (host/CI); Testcontainers would need Docker inside the build | Run the H2 tests in the build stage (`-x` only the integration tests): slower images, duplicate CI work |
| D7 | **Configure containers through environment variables only, with `${VAR:host-default}` placeholders in `application.yaml`; no `docker` Spring profile** (implemented in step 0) | Containers differ from host runs only in *where* things are (`postgres`, `user-service`, `otel-collector`), which is exactly what variables are for. The same image then runs in Compose, Kubernetes or anywhere else; a `docker` profile would hard-code Compose host names into the image and add an `application-docker.yaml` per service to keep in sync. The OTLP endpoint isn't Spring configuration at all (agent: `OTEL_EXPORTER_OTLP_ENDPOINT`). Revisit if a container-only *behaviour* difference appears (e.g. different pool sizes or logging) | `application-docker.yaml` per service activated by `SPRING_PROFILES_ACTIVE=docker`; `SPRING_DATASOURCE_URL` repeated per container (before step 0) |
| D8 | **One network, service names as hostnames; publish service ports on `127.0.0.1` only (gateway on all interfaces)** | Same URLs as the `http/` environments; nothing but the gateway is exposed beyond the machine | No published service ports: breaks the `direct` environment and Swagger UI on `:8083` |
| D9 | **Healthchecks on `/actuator/health/readiness` with a `bash` `/dev/tcp` probe; gateway waits for `service_healthy`** | No extra packages (C6); readiness excludes the payment circuit breaker (2.6) | Install `curl` (larger image, more CVEs); a Java-based probe (JVM start cost every 10s) |
| D10 | **Run hardening: non-root UID 10001, read-only root filesystem + `tmpfs /tmp`, `init: true`, `stop_grace_period: 40s`, `mem_limit` + `MaxRAMPercentage=75`, `ExitOnOutOfMemoryError`** | Matches 2.4 (only `/tmp` is written), clean shutdown (C9), predictable memory (C10), and a crashed JVM is restarted instead of limping on | Defaults (root, writable FS): needlessly weaker |
| D11 | **Secrets only from the environment** (`ANTHROPIC_API_KEY`, JWT keys, DB passwords from the host shell or a git-ignored `.env`); add `.env` to `.gitignore` | Same model as today; nothing sensitive in images or Git | Compose `secrets:` files: better for shared hosts, but Spring reads them only with extra config (`configtree:`). A candidate for the production setup |
| D12 | **Keep `JWT_ISSUER=http://localhost:8081` in containers** | It is a claim value, not a URL that gets called; changing it means changing it in every service and for every client at once | Set it to `http://user-service:8081`: purely cosmetic and breaks tokens issued by a host-run user-service |
| D13 | **No Docker log shipping; logs stay on stdout and go to Loki through OTLP** | Already correlated with traces; avoids double ingestion | Loki Docker driver or Promtail/Alloy tailing: duplicates, and loses the OTLP structured metadata |
| D14 | **Image naming `observability/<service>:local` for Compose builds**; versioned tags and a registry come with CI | Enough for local use; CI tagging (`git describe`, SHA) is a separate step | Push to a registry now: no registry is set up |

---

## 6. Implementation plan

Each step is small, reviewable and keeps the host workflow working. Run `./gradlew build` after each one.

0. **Done: externalized configuration.** `DB_HOST`/`DB_PORT` and `<SERVICE>_HTTP_PORT` placeholders; the services
   fall back to Compose's `<SERVICE>_DB_PASSWORD`; the default gateway/JWKS URLs follow the ports; Grafana admin
   credentials are variables; `.env.example`; ignore rules for `.env` and key files. `ApplicationConfigurationTest`
   in every service checks the host defaults and the overrides. No Spring profile (D7).
1. **Housekeeping (no behaviour change):** `.dockerignore` (`build/`, `**/build/`, `.gradle/`, `.idea/`, `prompts/`,
   `http/`, `*.md` except needed docs, `.env*`, `secrets/`); fix the comment drift from C13.
2. **Gradle task `copyOtelAgent`** per service: copies the `otelAgent` jar to `build/otel/opentelemetry-javaagent.jar`.
   `bootRun` keeps resolving it as today.
3. **`Dockerfile`** as in 4.2. Verify: `docker build --build-arg SERVICE=user-service .` for each service, plus a
   `buildx` amd64 build on the arm64 machine.
4. **Compose `apps` profile** as in 4.3. Verify:
   - `docker compose up -d` starts exactly the same services as before;
   - `docker compose --profile apps up -d --build` gets all four healthy;
   - `http/*.http` runs green in both environments; the `ServiceDown` alert stays inactive; traces, metrics and logs
     of all four services appear in Grafana with the right `service_name`;
   - `docker compose stop` shuts down within the grace period, without SIGKILL.
5. **Docs:** README (Quick start "run everything in containers", the variables in 2.3), root AGENTS.md (commands, the
   `apps` profile, the rule that `OTEL_SERVICE_NAME` = Gradle project name), `http/README.md`.
6. **Optional follow-ups:** CI image build and push for both architectures;
   cAdvisor for container metrics (PLAN.md item 6); Class Data Sharing / AOT cache to shorten startup; a `jlink`
   runtime to shrink the image.

---

## 7. Out of scope

- Kubernetes manifests and Helm charts, production topology (HA, object storage, long retention: PLAN.md item 9).
- TLS between services and service-to-service authentication (ADR-0008).
- Changing any application behaviour, endpoint, metric or configuration key.
