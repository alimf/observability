# Dockerization: assessment and plan

**Status:** Implemented and reviewed (2026-12-14). [Section 8](#8-independent-review-2026-12-14) has the verified results, the
open findings and the verdict for CI. Section 4 describes the design, section 5 the decisions.

**Progress:** steps 0–5 of the [implementation plan](#6-implementation-plan) are done: externalized configuration,
`.env.example` and ignore rules; `.dockerignore`; the Gradle task `dockerArtifacts`; the root `Dockerfile`
(section 4.2); `compose.app.yml` for running the services in Compose (section 4.3); separate networks and
loopback-only ports (section 4.5); probe groups, health checks and startup order (section 4.6); telemetry in
containers (section 4.7). Sections 1–3 describe the state *before* them; where that changed, the text says
so.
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
8. [Independent review](#8-independent-review-2026-12-14) (verified results, findings, CI readiness)

---

## 1. Current state

### 1.1 Build

| Item | Value | Where |
|---|---|---|
| Build tool | Gradle wrapper **9.9.4** (9.7.1 before C1 was fixed), multi-project (`libs:common`, `services:*`) | `gradle/wrapper/gradle-wrapper.properties`, `settings.gradle` |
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
`/actuator/info`, and have `spring.lifecycle.timeout-per-shutdown-phase: 20s` (30s until `docs/container-lifecycle.md`). Boot 4 shuts down gracefully by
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
| OTLP endpoint | `otel.exporter.otlp.endpoint=http://localhost:4318` in `deploy/otel/agent.properties` (step 3: line removed; the agent's default is the same URL) | yes (`OTEL_EXPORTER_OTLP_ENDPOINT`) | `http://otel-collector:4318` |
| `service.name` | `OTEL_SERVICE_NAME` set by `bootRun` only | yes (env var) | must be set per container (see 2.6) |
| `deployment.environment.name` | `local` (agent properties, collector default; step 3: removed from the agent properties, the Collector's default still applies) | yes (`OTEL_RESOURCE_ATTRIBUTES`) | `local` for Compose (unchanged) |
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
| 5432 | postgres | published on all interfaces with dev passwords (now `127.0.0.1` only, see 4.5) |
| 4317 / 4318 | collector OTLP gRPC / HTTP | host-run services push to `localhost:4318` (4317 is no longer published, see 4.5) |
| 13133 | collector health (loopback only) | |
| 9090, 9093, 3200, 3100, 3000 | Prometheus, Alertmanager, Tempo, Loki (loopback), Grafana | |

Host-run and containerized services use the **same ports**, so the two modes can't run the same service at the
same time. That's why the containers are opt-in, in a separate Compose file (decision D2).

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
- **Connections:** the three services with a database use up to 30 (HikariCP default 10 each),
  below PostgreSQL's default 100 (`docs/resource-sizing.md`).

### 2.6 Metrics, logging and tracing

| Signal | How it works today | What changes in a container |
|---|---|---|
| Traces | OTel agent auto-instrumentation (HTTP server/client, JDBC, Spring) → OTLP → collector → Tempo. 100% sampling | Only the endpoint (`OTEL_EXPORTER_OTLP_ENDPOINT`) |
| Metrics | Agent (JVM, Hikari, HTTP) + custom meters through the OTel API (`orders.*`, `users.*`, Resilience4j `paymentClient`) + allow-listed Micrometer meters through the agent's bridge (ADR-0009), **pushed** every 10s → collector → Prometheus OTLP receiver. No scraping of the services | Nothing. Prometheus `job` = `service.name`, so **`OTEL_SERVICE_NAME` must be the Gradle project name** (`api-gateway`, `user-service`, `order-service`, `product-service`), or the `ServiceDown` alert (`absent_over_time(target_info{job=...})`) and the dashboards break |
| Logs | ECS JSON on stdout (`StructuredLogEncoder`), plus the agent's Logback appender → OTLP → Loki with `trace_id`/`span_id`/`requestId` as structured metadata | Logs still also go to stdout (`docker compose logs`). **Don't** add a Docker log driver for Loki, or every line is ingested twice |
| Correlation | `X-Request-Id` (gateway `RequestIdFilter`, `libs/common` `RequestLoggingFilter`) and W3C `traceparent` (agent) | none |
| Health | Actuator liveness/readiness groups | used for Compose healthchecks (see D9) |

Points to watch:

- **`service.instance.id`** is generated by the agent at every start, so each container restart is a new Prometheus
  `instance`. That's expected with pushed metrics and needs no change.
- **Don't use `/actuator/health` for container health in order-service:** `management.health.circuitbreakers` is on,
  so an open `paymentClient` breaker (a payment outage) would turn the whole health DOWN, and the container would be
  restarted for a downstream problem. Use the `liveness` and `readiness` groups, which contain only the application
  state (since 4.6, readiness also includes the service's own database; the circuit breaker stays out).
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
- Dev-only exposure already present: PostgreSQL on all interfaces with default passwords (fixed: every port is
  loopback-only since 4.5), and Grafana's anonymous viewer with the default admin (unchanged; acceptable for local use
  only).

---

## 3. Containerization and architecture compatibility issues

| # | Issue | Impact | Resolution |
|---|---|---|---|
| C1 | **Fixed: Gradle 9.7.1 couldn't run on JDK 27.** Upgraded to Gradle 9.9.4 (runs on 17–27 since 9.8.0), so JDK 27 is the only JDK the project needs, on the host and in the image. Original finding: On JDK 27, the build fails with `Unsupported class file major version 71` while compiling the build scripts. On JDK 21 it works and still compiles with the JDK 27 toolchain (seen on this machine, where `JAVA_HOME` points to JDK 27) | A builder image with only JDK 27 can't run the build | The builder stage runs Gradle on **JDK 21** and gives it **JDK 27** as a toolchain (`org.gradle.java.installations.paths`), see D4. Also affects developers whose `JAVA_HOME` is 27; a follow-up could pin `org.gradle.java.home` or upgrade Gradle once it supports 27 |
| C2 | **No foojay toolchain resolver**, so Gradle can't download JDK 27 by itself | Same as C1 | The builder image installs the JDK itself |
| C3 | **The OTel agent is attached only by `bootRun`** | A `java -jar` container has no telemetry and no `service.name` | Put the agent jar and `agent.properties` into the image. The jar is copied from the `otelAgent` configuration by a small Gradle task, so the version stays defined in one place (D5) |
| C4 | **Apple Silicon (arm64) development, amd64 CI/servers** | Cross-building with QEMU runs Gradle under emulation, which is slow and sometimes fragile | The builder stage runs on the **build platform** (`--platform=$BUILDPLATFORM`): bytecode doesn't depend on the CPU, so the jar is built once natively, and only the runtime stage is per target platform. Every infrastructure image and `eclipse-temurin:27-jre` exist for arm64 and amd64 |
| C5 | **Netty native transport** in the gateway is glibc-based | On musl (Alpine) it falls back to NIO or needs extra libraries | Use the glibc (Ubuntu) Temurin JRE, not `-alpine` (D3) |
| C6 | **Runtime image has no `curl`/`wget`** (`eclipse-temurin:27-jre`, Ubuntu 26.04: checked) | Usual HTTP healthchecks don't work | Use a `bash` `/dev/tcp` probe of the readiness endpoint. `bash` is in the image, and installing `curl` would only add attack surface (D9) |
| C7 | **Same ports in both modes** | A containerized service and its host-run twin can't both run | Containers are opt-in (`compose.app.yml`) and replace their host counterparts (D2) |
| C8 | **Startup ordering** (`postgres-init` must finish first; order/product need user-service only lazily) | Flyway/login failures on a fresh volume | `depends_on` with `service_completed_successfully` for `postgres-init`. No hard dependency on user-service: JWKS is fetched on the first authenticated request |
| C9 | **Shutdown:** Docker's default stop timeout (10s) is shorter than the 30s graceful shutdown phase | In-flight requests are killed with SIGKILL | `stop_grace_period: 40s`, an exec-form `ENTRYPOINT` so the JVM receives SIGTERM, and `init: true` to reap child processes (D10) |
| C10 | **Container memory** | The JVM sizes its heap from the container limit; without a limit it may assume the whole Docker VM | CPU and memory limits per service, no swap, `-XX:MaxRAMPercentage=35` (originally 75, which overcommitted: `docs/resource-sizing.md`) (D10) |
| C11 | **Testcontainers tests inside `docker build`** would need Docker-in-Docker | Image builds would fail or be slow | The image build runs `bootJar` only; tests stay in `./gradlew build` on the host/CI (D6) |
| C12 | **Large build context** (`build/`, `.gradle/`, `.idea/`, `prompts/`) | Slow builds, cache misses | Add a `.dockerignore`. Done: the context went from about 400 MB / 1,800 files (375 MB of it `services/*/build`) to about 1 MB / 130 files; see 4.2 |
| C13 | Doc/config drift seen during the inspection, not blocking: `collector.yaml` and root AGENTS.md mention `--web.enable-otlp-receiver` (the Prometheus 3 flag), but Compose runs Prometheus 2.54.1 with `--enable-feature=otlp-write-receiver`, which is correct for 2.x. The Loki comment in `docker-compose.yml` says Prometheus scrapes Loki's `/metrics`, but `prometheus.yml` has no such job | Misleading docs | Fix the comments in a separate small change |

---

## 4. Proposed container architecture

### 4.1 Overview

```mermaid
flowchart LR
    dev["Developer / http/*.http"] -- ":8080" --> gw
    subgraph net["Compose networks (see 4.5)"]
        subgraph apps["compose.app.yml (opt-in)"]
            gw["api-gateway"]
            us["user-service"]
            os["order-service"]
            ps["product-service"]
        end
        subgraph infra["docker-compose.yml (unchanged, always started)"]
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

Ways of working (`APP=-f docker-compose.yml -f compose.app.yml`):

| Mode | Command | Services run |
|---|---|---|
| **Host (unchanged, default)** | `docker compose up -d`, then `./gradlew :services:<name>:bootRun` | on the host, as before |
| **Containers** | `docker compose $APP up -d --build` | in Compose, next to the infrastructure |
| **Mixed** (e.g. debug one service on the host) | `docker compose $APP up -d`, then `docker compose $APP stop order-service api-gateway` and `bootRun` both on the host | the gateway and the debugged service on the host, the others in containers |

In the mixed mode the host-run gateway reaches the containers through their published ports (`localhost:8081`, ...),
and the host-run service reaches Postgres and the Collector the same way. Containers never call back to the host
(no `host.docker.internal`): inside Compose every address is a service name.

Nothing changes for the host mode: `docker-compose.yml` is untouched, and the services start only when
`compose.app.yml` is named.

### 4.2 Image (one Dockerfile for all four services)

Implemented in step 3: the root `Dockerfile`, with the service as a build argument. The build context is the
repository root, because every service needs the root build, `libs/common` and the wrapper.

**Build context (`.dockerignore`).** An allow-list: everything is excluded, then only the wrapper
(`gradlew`, `gradle/wrapper/gradle-wrapper.{jar,properties}`), `settings.gradle`, `build.gradle`,
`deploy/otel/agent.properties`, `libs/` and `services/` are let back in. Inside those, build output and test reports
(`build/`), caches (`.gradle/`), IDE output, tests, Markdown, IDE/OS files, logs and anything secret-looking (`.env*`,
`secrets/`, `*.pem`, `*.key`, `*.p12`, `*.jks`) stay out. A source package named `build`, `out` or `bin` is kept,
as in `.gitignore`. Checked by planting such files and listing the context:

| | Context sent to the builder | Files |
|---|---|---|
| No `.dockerignore` | about 400 MB (`services/*/build` 375 MB, `.git` 6 MB, `.gradle` 5 MB, `.idea`, `build/`, docs, `prompts/`) | about 1,800 |
| With it | about 1 MB | about 130 |

Intentionally included build artifacts: only `gradle/wrapper/gradle-wrapper.jar`, the committed wrapper. The prebuilt
path doesn't read the main context at all (BuildKit sends only the `.dockerignore`). Its `--build-context prebuilt=...`
is a separate context that the root `.dockerignore` doesn't filter. It holds exactly what `dockerArtifacts` (a `Sync`
task) puts there: `app.jar`, `otel/opentelemetry-javaagent.jar` and `otel/agent.properties`. A new build input (a root
`gradle.properties`, a version catalog) must be added to the allow-list, or the source build won't see it.

```bash
# From source (default): Gradle runs inside the builder stage.
docker build --build-arg SERVICE=user-service -t observability/user-service:local .

# From a prebuilt jar (for CI): build the artifacts first, then pass their folder as the "prebuilt" context.
./gradlew :services:user-service:dockerArtifacts
docker build --build-arg SERVICE=user-service --build-arg ARTIFACTS=prebuilt \
  --build-context prebuilt=services/user-service/build/docker -t observability/user-service:local .

# Optional metadata, normally set by CI.
docker build ... --build-arg VERSION=1.2.3 --build-arg REVISION=$(git rev-parse HEAD) \
  --build-arg CREATED=$(date -u +%Y-%m-%dT%H:%M:%SZ) .
```

Stages:

| Stage | Platform | Does |
|---|---|---|
| `jdk` | build | Temurin JDK 27: base of `source-build` and the `java` for `layers` |
| `source-build` | build | On the `jdk` stage: Gradle runs on JDK 27, which is also the toolchain (C2), and runs `:services:<SERVICE>:dockerArtifacts`, with the Gradle home in a BuildKit cache mount |
| `source` / `prebuilt` | – | The artifacts: `app.jar`, `otel/opentelemetry-javaagent.jar`, `otel/agent.properties`. `ARTIFACTS` picks one; `prebuilt` is empty unless `--build-context prebuilt=...` replaces it |
| `layers` | build | `java -Djarmode=tools -jar app.jar extract --layers` (D15) |
| `runtime` | target | Temurin JRE 27, user `app` (UID 10001), the layers in `/app`, exec-form `ENTRYPOINT` with the agent |

Properties of the image:

- **Both paths share everything after the artifacts**, and the Gradle task that produces them. The jar is
  reproducible: a host-built and a container-built `app.jar` are byte-identical (checked).
- **No secrets and no environment-specific values baked in.** `agent.properties` now holds only
  environment-independent settings (protocol, exporters, export interval, MDC capture). The endpoint and
  `deployment.environment.name` come from `OTEL_EXPORTER_OTLP_ENDPOINT` and `OTEL_RESOURCE_ATTRIBUTES` at run time;
  without them the agent's default `http://localhost:4318` and the Collector's default `local` apply, exactly as
  before for `bootRun`. Application configuration comes from the environment (D7).
- **`OTEL_SERVICE_NAME` defaults to `SERVICE`**, the Gradle project name, which alerts and dashboards depend on.
- **`JAVA_TOOL_OPTIONS`** defaults to `-XX:MaxRAMPercentage=35 -XX:+ExitOnOutOfMemoryError`. Setting it at run time
  replaces the defaults; add or override single flags with `JDK_JAVA_OPTIONS` instead. `MALLOC_ARENA_MAX=2` limits
  native memory fragmentation (`docs/resource-sizing.md`). Arguments to `docker run` go to the application.
- **Non-root, read-only code**: UID/GID 10001 without home or shell; `/app` belongs to root. Runs with
  `--read-only --tmpfs /tmp` (checked). No Gradle, sources, JDK tools or build cache in the image.
- **Pinned bases** (D16): Docker Official Images, by version tag and multi-platform index digest; the Dockerfile
  frontend is pinned the same way.
- **OCI labels**: `title`, `description`, `version`, `revision`, `created`, `source`, `url`, `base.name`.
- **Multi-arch**: the jar is built and unpacked on the build platform; `docker buildx build --platform linux/amd64`
  on an arm64 machine takes about 20 s more than a native build (checked).

Measured for user-service: image 194 MB compressed (659 MB unpacked, of which the JRE base is 497 MB); layers:
dependencies 62 MB, OTel agent 27 MB, application (classes and `libs/common`) 61 KB. A rebuild after a code change
takes about 10 s and, with the build cache, changes only the application layer. The JVM stops on SIGTERM within a second (exit 143). One
thing to know: when the Collector is unreachable, the agent's final export makes the stop end with exit 137 instead.

### 4.3 Compose additions (`compose.app.yml`)

Implemented in step 4. `compose.app.yml` adds the four services on top of `docker-compose.yml`, which stays unchanged.

```bash
docker compose -f docker-compose.yml -f compose.app.yml up -d --build   # build from source and start everything
docker compose -f docker-compose.yml -f compose.app.yml down            # stop everything; named volumes stay
```

`COMPOSE_FILE=docker-compose.yml:compose.app.yml` in `.env` makes plain `docker compose ...` include both files.

**Images.** Each service has `build` (the root `Dockerfile`, `SERVICE=<name>`) and
`image: ${<SERVICE>_IMAGE:-${IMAGE_PREFIX:-observability}/<service>:${IMAGE_TAG:-local}}` (`USER_SERVICE_IMAGE`, `ORDER_SERVICE_IMAGE`,
`PRODUCT_SERVICE_IMAGE`, `API_GATEWAY_IMAGE`):

- Local: `up --build` builds and tags `observability/<service>:local`.
- Supplied: set the variable to an immutable reference (`registry/name@sha256:...`) and use `up --no-build`. Compose
  pulls the image when it isn't present (checked with a local registry and a digest reference: pulled, not built,
  healthy). Never combine a digest reference with `--build`: Compose would try to tag a local build with it.

**Addresses are service names, hard-coded:** `DB_HOST=postgres`, `DB_PORT=5432`,
`USER_SERVICE_JWKS_URI=http://user-service:8081/...`, the gateway's `*_SERVICE_URL=http://<service>:<port>` and
`OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4318`. They are not read from `.env`, because `.env` holds the
host-run values (`DB_HOST=localhost`, ...).

**Passed through only when set** in the shell or `.env` (Compose's valueless `VAR:` entries): `JWT_ISSUER`,
`JWT_AUDIENCE`, `APP_ENVIRONMENT`, `OTEL_RESOURCE_ATTRIBUTES`, `OTEL_TRACES_SAMPLER(_ARG)`, user-service's
`JWT_PRIVATE_KEY`/`JWT_PUBLIC_KEY`, and order-service's `ANTHROPIC_API_KEY` and `ASSISTANT_*`. An unset variable isn't
passed at all, so the application default applies. An empty one would replace the default with "". The database
passwords use the same `${<SERVICE>_DB_PASSWORD:-<role>}` as `postgres-init`. `JAVA_TOOL_OPTIONS` is deliberately not
passed through: a value meant for host runs would replace the image's memory settings. `<SERVICE>_JVM_OPTIONS` sets
`JDK_JAVA_OPTIONS`, which adds to them.

| Service | Host port | `depends_on` | Default CPU / memory limit |
|---|---|---|---|
| user-service | `127.0.0.1:${USER_SERVICE_HTTP_PORT:-8081}` | `postgres-init` completed, `otel-collector` started | 2.0 / 640m |
| order-service | `127.0.0.1:${ORDER_SERVICE_HTTP_PORT:-8082}` | same | 1.0 / 768m (Spring AI) |
| product-service | `127.0.0.1:${PRODUCT_SERVICE_HTTP_PORT:-8083}` | same | 1.0 / 640m |
| api-gateway | `127.0.0.1:${API_GATEWAY_HTTP_PORT:-8080}` (all interfaces until 4.5) | the three services healthy, `otel-collector` started | 1.0 / 448m |

Limits are configurable (`<SERVICE>_CPU_LIMIT`, `<SERVICE>_MEMORY_LIMIT`); rationale in `docs/resource-sizing.md`.

All four share an `x-app` anchor:
- `init: true` and `stop_grace_period: 40s`;
- `read_only: true` with a tmpfs `/tmp` (`docs/container-security.md`);
- `restart: on-failure`: restarts after crashes, `ExitOnOutOfMemoryError` and failed starts (`docs/container-lifecycle.md`,
  also for what happens when Docker itself restarts);
- a readiness healthcheck over bash `/dev/tcp`, every 10 s, with a 90 s start period and checks every 2 s while
  starting.

Container ports stay the defaults; the `*_HTTP_PORT` variables change only the published host port.

Verified (2026-12-11), in both modes, with the same smoke test through the gateway:
- the flow passes: register, log in, `users/me`, six orders (also proves JWKS over `user-service:8081`), order list,
  public products, 401 without a token;
- `target_info` and HTTP metrics for all four jobs in Prometheus, `orders_created_total` for order-service;
- all four `service_name`s in Loki and Tempo; no `ServiceDown` alert.

In containers additionally:
- all four were healthy 37 s after `up` (cached images);
- they run as UID 10001 under `docker-init`;
- `docker compose stop` took 4 s, every service exiting with 143 (SIGTERM, no SIGKILL).

Plain `docker compose up -d` still starts exactly the infrastructure.

### 4.4 What stays exactly as it is

- `docker compose up -d` (without `compose.app.yml`) starts the same infrastructure as before, nothing more;
  `docker-compose.yml`, its services, volumes and monitoring configuration are unchanged.
- `bootRun`, every `application.yaml` and their defaults. `deploy/otel/agent.properties` lost its two
  environment-specific lines in step 3, but they equal the agent's and the Collector's defaults, so `bootRun` sends
  the same telemetry.
- The `http/` environments: `gateway` (`:8080`) and `direct` (`:8081`–`:8083`) work against either mode, because
  the containers publish the same ports.
- Grafana dashboards, alerts and Loki queries: same `service.name`, same metric names.

### 4.5 Networking and port exposure

Implemented after step 5. Containers find each other by **service name through Docker's DNS**. There are no
container IPs, no `container_name`, no `network_mode: host` and no links. They sit on four networks, each holding
only the services that talk to each other. A container can't even resolve a name outside its networks.

```mermaid
flowchart LR
    host["Host: browser, curl, http/, bootRun"]
    subgraph apps["apps (compose.app.yml)"]
        gw["api-gateway"]
    end
    subgraph svc["user / order / product service"]
        us["services"]
    end
    subgraph data["data"]
        pg[("postgres")]
        init["postgres-init"]
    end
    subgraph telemetry["telemetry"]
        col["otel-collector"]
    end
    subgraph monitoring["monitoring"]
        prom["prometheus"] --> am["alertmanager"]
        tempo["tempo"]
        loki["loki"]
        graf["grafana"]
    end
    gw -- "apps: http://<service>:808x" --> us
    us -- "apps: JWKS user-service:8081" --> us
    us -- "data: postgres:5432" --> pg
    init -- "data" --> pg
    gw & us -- "telemetry: otel-collector:4318" --> col
    col -- "monitoring" --> tempo & prom & loki
    graf -- "monitoring" --> prom & tempo & loki
    host -. "127.0.0.1 published ports" .-> gw & us & pg & col & graf
```

| Network | Defined in | Members | Carries |
|---|---|---|---|
| `apps` | `compose.app.yml` | api-gateway, user-, order-, product-service | gateway routes, JWKS (order/product → user), and order-service's outbound internet (Anthropic API) |
| `data` | `docker-compose.yml` | postgres, postgres-init, user-, order-, product-service | JDBC, database setup |
| `telemetry` | `docker-compose.yml` | otel-collector, all four services | OTLP intake (`otel-collector:4318`) |
| `monitoring` | `docker-compose.yml` | otel-collector, prometheus, alertmanager, tempo, loki, grafana | collector → backends, Grafana → backends, Prometheus → Alertmanager |
| none | | tempo-init (`network_mode: none`) | only chowns its volume |

What this isolates:
- The gateway can't reach Postgres (it has no data network).
- No service can reach Prometheus, Loki, Tempo, Grafana or Alertmanager, only the Collector's intake.
- The monitoring backends can reach neither Postgres nor the services.
- The Collector is the only bridge between `telemetry` and `monitoring`, and it reaches only the backends.

None of the networks is `internal: true`. Postgres and the Collector publish ports for host-run services, which needs
a network with a gateway. order-service needs the internet for the Anthropic API.

**Published ports: all on `127.0.0.1`.** They exist for host-run services and for developer access, never for
container-to-container traffic, and none is reachable from the LAN (checked against the machine's LAN address).

| Host port | Service | Needed for |
|---|---|---|
| 8080 | api-gateway | the API entry point (http/ `gateway` environment, README examples) |
| 8081, 8082, 8083 | user-, order-, product-service | http/ `direct` environment, Swagger UI on 8083, debugging; the mixed mode's host-run gateway |
| 5432 | postgres | host-run services, psql/IDE |
| 4318 | otel-collector | OTLP/HTTP from host-run services |
| 13133 | otel-collector | health check |
| 3000 | grafana | UI |
| 9090, 9093 | prometheus, alertmanager | UIs and APIs |
| 3200, 3100 | tempo, loki | query APIs for curl/logcli (Grafana uses the network) |

Not published: the Collector's OTLP gRPC port 4317 (the agent uses HTTP; containers can still use
`otel-collector:4317`), Tempo's OTLP receivers, and `postgres-init`/`tempo-init`.

The one outbound path to the host is Prometheus' `macbook` scrape job (`host.docker.internal:9100`, node_exporter
on the developer's machine), through `extra_hosts: host-gateway`. That is a host name, not host networking.

Changes from before:
- every published port was moved to `127.0.0.1`: Postgres, the Collector, Prometheus, Alertmanager, Tempo, Grafana
  and the gateway had been on all interfaces, so Postgres with its dev passwords was reachable from the LAN;
- 4317 is no longer published;
- the single `default` network became four;
- `tempo-init` has no network.

To make the gateway or Grafana reachable from another device, change its port mapping to `"8080:8080"` locally.

Verified (2026-12-11), all containerized:
- **Required paths work:**
  - the smoke test through the gateway;
  - product-service validates a real token (403 for a non-admin, so the JWKS fetch from user-service works) and
    rejects a forged one (401);
  - all four services appear in Prometheus, Loki and Tempo, and Prometheus lists `alertmanager:9093` as active;
  - Grafana's Prometheus and Loki data sources report OK, and a Tempo search through Grafana's proxy returns traces;
  - the `macbook` target is up, and order-service reaches `api.anthropic.com:443`.
- **Isolation holds:** probes from the service containers and from a throwaway container on each network show exactly
  the paths in the table above open and the rest blocked (e.g. gateway → postgres, services → prometheus/loki/
  grafana/tempo/alertmanager, monitoring → postgres/services, data → collector).
- **Host and mixed modes:** with plain `docker compose up -d` and four `bootRun`s, the same smoke test passes and all
  four services report telemetry. With user/product in containers and order-service plus the gateway on the host,
  it passes too.

### 4.6 Health checks and startup orchestration

Implemented after 4.5. Nothing sleeps or waits without a limit. Every dependency is a health state or a completed
one-shot job, and every health check has a bounded start window.

**Spring Boot probe groups** (`management.endpoint.health.group.*` in each `application.yaml`, explicit since this
step; before, the probes used Boot's defaults, which contain only the availability state):

| Group | user, order, product | api-gateway | Used by |
|---|---|---|---|
| `liveness` (`/actuator/health/liveness`) | `livenessState` | `livenessState` | Kubernetes liveness and startup probes |
| `readiness` (`/actuator/health/readiness`) | `readinessState`, `db` | `readinessState` | the Compose healthcheck, Kubernetes readiness |

- **Liveness never depends on an external system.** Not PostgreSQL, the Collector, Prometheus, user-service's JWKS
  or the payment circuit breaker. An outage of any of them would get every instance restarted, and a restart fixes
  none of them.
- **Readiness includes the service's own database.** Each service owns its database (ADR-0003), and without it
  practically every API request fails. A not-ready instance gets no traffic, from a Kubernetes Service or, in
  Compose, from dependents waiting for `service_healthy`, until the database is back. Hikari reconnects by itself.
  The cost: a database outage takes all instances of that one service out of rotation, which only changes the error
  callers see (no endpoint instead of a 500 after a timeout).
- **Readiness excludes** user-service's JWKS (order/product verify cached keys, and only new key IDs need
  user-service), order-service's payment circuit breaker (a payment outage fails new payments, not reads), and,
  for the gateway, the services behind it (a down service fails only its own routes).
- Boot validates group membership at startup, so a group naming a missing contributor (e.g. `db` without a
  DataSource) stops the application instead of being silently ignored.
- `HealthProbesTest` in each service loads these groups from the main `application.yaml`. It checks membership and,
  for the database services, that a failing database check makes readiness 503 while liveness stays 200. Without
  `db` in readiness, the user-service test fails.

**Compose health checks** use only what each image contains:

| Service | Check | Tool in the image | Start window |
|---|---|---|---|
| postgres | `pg_isready --host=127.0.0.1` | `pg_isready` | 60 s, checked every 1 s |
| prometheus, alertmanager | `wget --spider /-/ready` | BusyBox `wget` | 30 s, every 1 s |
| tempo | `wget --spider /ready` (ready about 15 s after start, once the ingester joined its ring) | BusyBox `wget` | 60 s, every 2 s |
| grafana | `wget --spider /api/health` | BusyBox `wget` | 60 s, every 1 s |
| user, order, product, api-gateway | readiness over bash `/dev/tcp` (D9) | `bash` | 90 s, every 2 s |
| loki, otel-collector | none: distroless, no shell or HTTP client | – | – |

Postgres is checked over TCP, because on a fresh volume the image first runs a temporary socket-only server for
initialization, which a socket check would already report as ready. For Loki and the Collector, check from the host:
`curl localhost:3100/ready` and `curl localhost:13133`.

**Startup dependencies:**

| Service | Waits for | Why |
|---|---|---|
| postgres-init | postgres `service_healthy` | creates roles and databases |
| user, order, product | postgres-init `service_completed_successfully`; otel-collector `service_started` | Flyway needs its database and role. The Collector isn't needed to start: the agent exports asynchronously and retries |
| api-gateway | user, order, product `service_healthy` | routes to them |
| otel-collector | tempo, prometheus `service_healthy`; loki `service_started` (no check possible) | the first exports don't fail; the exporters retry anyway |
| tempo | tempo-init `service_completed_successfully` | volume ownership |
| grafana | prometheus, tempo, loki `service_started` | it queries data sources on demand, so health isn't needed |

order- and product-service don't wait for user-service: they fetch JWKS on the first authenticated request.

**Confirming readiness with `--wait`:**

```bash
docker compose -f docker-compose.yml -f compose.app.yml up -d --build --wait --wait-timeout 300
```

- Returns 0 once every service with a health check is healthy, every one-shot job (`postgres-init`, `tempo-init`)
  has completed, and the rest are running.
- Returns non-zero when a service turns unhealthy or exits, or when the timeout passes. It never waits without a
  limit; without `--wait-timeout` it waits as long as the health checks allow, which is bounded too (start window
  plus 3 failed checks).
- It fails at once on a container that is *currently* unhealthy, e.g. right after a dependency recovered. Rerun it
  after one check interval (10 s).
- For the infrastructure alone use `make infra-up`: nothing depends on `postgres-init` there, so Compose (seen with v5.6.0)
  reports its normal exit as a failure of `docker compose up -d --wait`. In CI, `--wait` is the readiness gate.

**Verified (2026-12-11), from a clean environment:** a separate Compose project with new, empty volumes, and images
rebuilt.
- **Startup:** `up -d --wait` returned 0 after 45 s, every service healthy. The Collector started once Tempo and
  Prometheus were healthy, and the gateway once the three services were. The smoke test passed, and telemetry for
  all four services reached Prometheus, Loki and Tempo.
- **Database stopped:**
  - user, order and product went to readiness 503 at once, with liveness staying 200; the gateway stayed ready.
  - Docker marked the three unhealthy after about 60 s and didn't restart them.
  - Requests that needed a database failed (the gateway returned 504).
  - After Postgres came back, the services were ready again within 8 s, and `up --wait` passed one interval later.
- **Failed start:** user-service recreated without a database exited and restarted (`restart: on-failure`), and
  `up --wait --wait-timeout 60` failed after 7 s instead of hanging. Once Postgres was back, it was healthy within
  9 s.

**Kubernetes mapping** (for a future deployment; Docker ignores liveness):

| Kubernetes probe | Endpoint | Suggested settings |
|---|---|---|
| `startupProbe` | `/actuator/health/liveness` | `periodSeconds: 2`, `failureThreshold: 45` (90 s, like the Compose start window) |
| `livenessProbe` | `/actuator/health/liveness` | `periodSeconds: 10`, `failureThreshold: 3` |
| `readinessProbe` | `/actuator/health/readiness` | `periodSeconds: 10`, `failureThreshold: 3` |

The probe paths are public (`app.security.public-paths`), served on the application port, and need no
Kubernetes-specific configuration. Boot also enables them automatically when it detects Kubernetes.

---

### 4.7 Telemetry in containers

Implemented after 4.6 and validated on 2026-12-11. The design from 2.6 holds, so containers needed almost no change:
the same image and agent configuration report the same telemetry, and only addresses differ.

| Signal | Host run (`bootRun`) | Container (`compose.app.yml`) | Duplicate prevented by |
|---|---|---|---|
| Metrics | agent → `http://localhost:4318` (published Collector port) | agent → `http://otel-collector:4318` (Docker DNS, `telemetry` network) | Pushed only. The services have no Prometheus endpoint (ADR-0009) and are never scraped. The Collector's `filter/metric-ownership` removes the two duplicated agent families (ADR-0010) |
| Traces | same endpoint | same endpoint | One agent per JVM, no Micrometer Tracing. One server span per service per request (checked with TraceQL) |
| Logs | ECS JSON on stdout, plus the agent's Logback appender → OTLP → Loki | same; Docker keeps the stdout copy (`docker compose logs`), rotated at 3 × 10 MB per container | Nothing ships Docker's copy (D13). One request's log line appeared once on stdout and once in Loki, with the same `trace_id` |
| Identity | `OTEL_SERVICE_NAME` from `bootRun` = Gradle project name | `OTEL_SERVICE_NAME=${SERVICE}` from the image | Same `job`. Every process has its own `service.instance.id` (= `instance`); containers also report `container.id` |

**Prometheus scrape targets.** Prometheus scrapes infrastructure only, by Compose service name on the `monitoring`
network:
- `otel-collector:8888`: the Collector's own pipeline metrics (`otelcol_*`, no `_total` suffix): items accepted,
  refused, sent and failed per signal, exporter queue usage. Every container's and host run's telemetry passes
  through the Collector, so this is where a broken pipeline shows. `collector.yaml` serves them on `0.0.0.0:8888`
  (`service.telemetry.metrics.readers`); the port isn't published.
- `macbook`: node_exporter on the host (unrelated to the services, unchanged).

The scrape also creates `target_info{job="otel-collector"}`. `ServiceDown` names its four jobs, so it isn't affected.

**What uses them:**
- The alert `TelemetryDataLost` (group `telemetry`, promtool test in `deploy/prometheus/tests/telemetry-rules.test.yml`)
  fires when an exporter gives up on items after its retries, or the memory limiter refuses them. It has one
  expression per signal: `increase()` drops the metric name, and one exporter's counters would collide.
- The runtime dashboard's row "Telemetry pipeline": received per signal, sent per backend, lost and queue usage.

**Validation (all four services in containers, built from scratch):**

| Check | Result |
|---|---|
| Scrape vs push | `up` exists only for `otel-collector` and `macbook`. The four services appear only through OTLP, one `instance` each |
| Series | 1,230 raw application series under the 389-request traffic of `docs/instrumentation-strategy.md` 12.5, the same count as there: no duplicates. The Collector adds 75 series |
| Collector accounting | Spans 3,469 received, 3,455 sent (one batch in flight). Logs 521 received, 521 sent. 0 failed, 0 refused. 171 data points filtered by `filter/metric-ownership` |
| Logs and correlation | stdout ECS lines carry `trace_id`, `span_id` and `requestId`. Loki held the same line once, with the same `trace_id`. Tempo's trace had one server span per service, and the same `service.instance.id`, `deployment.environment.name=local` and `container.id` as the logs |
| Dashboards | Every orders and runtime query returns data, except the ones driven by events that didn't occur in this traffic: timeouts, breaker rejections, order failures, assistant calls. Those were validated in strategy 13.2 |
| Loki stopped for 5 minutes under continuous traffic | 1,917 of 1,920 orders succeeded (3 simulated payment declines). Tempo and Prometheus exports were unaffected. `TelemetryDataLost` fired for `otlphttp/loki` / `log_records` once the Collector's retries ran out (4 records lost, 47 batches queued). After Loki was back, the queue drained, and 1,884 order-service log lines from the outage window arrived late |
| Host and container | Host runs report the same way (strategy 13.2, workload E). For the case where both run at once, see below |

**Run a service in one mode at a time.** Containers publish their ports on `127.0.0.1`. A host `bootRun` binds the
wildcard address, so it **starts anyway** on the same port, and macOS then routes `localhost:<port>` to the host
process while the gateway container keeps routing to the container. Measured with order-service: two instances
under one `job`, traffic split between them, and the job's pool capacity summed to 20 instead of 10. No event is
counted twice, but the job's dashboards mix two processes. Stop the container first
(`docker compose -f docker-compose.yml -f compose.app.yml stop order-service`), or start the host run on another port
(`ORDER_SERVICE_HTTP_PORT=18082`) when both are meant to run, as in strategy 13.2. Binding host runs to `127.0.0.1`
would make the overlap fail at startup: Docker's listener blocks a loopback bind but not a wildcard one. That isn't
done yet, because it also changes who can reach a host run.

Not changed: `OTEL_EXPORTER_OTLP_ENDPOINT` (already `otel-collector:4318` in containers, the agent's default
`localhost:4318` on the host); Collector receivers (`0.0.0.0`, reachable on the `telemetry` network); resource
attributes. `APP_ENVIRONMENT` sets only the ECS `service.environment` field. The OTLP `deployment.environment.name`
comes from the Collector's `resource/defaults` (`local`, inserted unless the service sets it through
`OTEL_RESOURCE_ATTRIBUTES`), so set both when running anything but `local`.

## 5. Implementation decisions

Proposed; confirm before implementation. "Alternatives" lists what was considered and why it wasn't chosen.

| # | Decision | Rationale | Alternatives |
|---|---|---|---|
| D1 | **Containerize the four services; keep the infrastructure definitions as they are** | They already work and are versioned; only the services are missing | Rewrite the stack (e.g. Helm/k8s) now: out of scope |
| D2 | **Services in a separate `compose.app.yml`, layered on `docker-compose.yml` with `-f` (or `COMPOSE_FILE`)** (implemented; originally planned as an `apps` profile in `docker-compose.yml`) | `docker-compose.yml` stays byte-for-byte unchanged and infrastructure-only; everything about running the services is in one file; the infrastructure file can't start the services by accident | An `apps` profile in `docker-compose.yml`: shorter command (`--profile apps`), but mixes both concerns in one file; `docker-compose.override.yml`: loaded automatically, which would break the infrastructure-only default |
| D3 | **Base image `eclipse-temurin:27-jre`** (Ubuntu, glibc), not Alpine or distroless | JDK 27 is available for arm64 and amd64; glibc for Netty's native transport; `bash` for healthchecks. A custom `jlink` runtime can come later | `27-jre-alpine` (musl, Netty caveat); distroless Java (images trail JDK releases and have no shell for healthchecks); Paketo buildpacks via `bootBuildImage` (less control over the agent, JDK 27 support uncertain); Jib (new plugin, needs approval) |
| D4 | **Multi-stage Dockerfile, builder on JDK 27 (Gradle and toolchain; JDK 21 until C1 was fixed), on `$BUILDPLATFORM`; a second path takes prebuilt artifacts (`ARTIFACTS=prebuilt` + `--build-context`) and shares the rest** (implemented) | One JDK for everything; no toolchain download needed (C2); native-speed builds for any target platform. CI that already ran `./gradlew build` can reuse its jar instead of compiling twice | Only build on the host and `COPY` the jar (the image is no longer reproducible from source alone); two Dockerfiles (the runtime part would drift); Gradle on JDK 21 with a JDK 27 toolchain (needed before Gradle 9.8; a second JDK to maintain) |
| D5 | **Bake the OTel agent and `agent.properties` into the image; the Gradle task `dockerArtifacts` copies the agent from the `otelAgent` configuration, next to `app.jar`** (implemented) | One place for the agent version (root `build.gradle`); the same telemetry as `bootRun`; the endpoint is overridden by env | Download the agent in the Dockerfile (second copy of the version, needs a checksum); `JAVA_TOOL_OPTIONS` agent mounted from the host (image no longer self-contained) |
| D6 | **The image build doesn't run tests** | Tests run in `./gradlew build` (host/CI); Testcontainers would need Docker inside the build | Run the H2 tests in the build stage (`-x` only the integration tests): slower images, duplicate CI work |
| D7 | **Configure containers through environment variables only, with `${VAR:host-default}` placeholders in `application.yaml`; no `docker` Spring profile** (implemented in step 0) | Containers differ from host runs only in *where* things are (`postgres`, `user-service`, `otel-collector`), which is exactly what variables are for. The same image then runs in Compose, Kubernetes or anywhere else; a `docker` profile would hard-code Compose host names into the image and add an `application-docker.yaml` per service to keep in sync. The OTLP endpoint isn't Spring configuration at all (agent: `OTEL_EXPORTER_OTLP_ENDPOINT`). Revisit if a container-only *behaviour* difference appears (e.g. different pool sizes or logging) | `application-docker.yaml` per service activated by `SPRING_PROFILES_ACTIVE=docker`; `SPRING_DATASOURCE_URL` repeated per container (before step 0) |
| D8 | **Service names through Docker DNS on four purpose-built networks (`apps`, `data`, `telemetry`, `monitoring`); every published port on `127.0.0.1`** (implemented, 4.5; originally one network with the gateway on all interfaces) | Each container reaches only what it talks to; nothing is reachable from the LAN, including Postgres with dev passwords; same URLs as the `http/` environments | One `default` network (no isolation); no published service ports (breaks the `direct` environment and Swagger UI on `:8083`); `internal: true` networks (breaks the published ports and order-service's internet access) |
| D9 | **Compose healthchecks on `/actuator/health/readiness` with a `bash` `/dev/tcp` probe; explicit probe groups: liveness = process only, readiness = process + own database; `service_healthy`/`service_completed_successfully` dependencies; infrastructure checks with the images' own tools** (implemented, 4.6) | No extra packages (C6); liveness can't cause restart storms; readiness reflects whether the service can serve; startup order without sleeps and bounded by the health checks | Install `curl` (larger image, more CVEs); a Java-based probe (JVM start cost every 10s); database in liveness (restarts don't fix a database outage); readiness without the database (traffic to instances that can only fail); sidecar healthchecks for Loki and the Collector (an extra container per service for little gain) |
| D10 | **Run hardening (`docs/container-security.md`): non-root UID 10001, no capabilities, `no-new-privileges`, read-only root filesystem + `tmpfs /tmp`, `init: true`, `stop_grace_period: 40s`, CPU and memory limits without swap + `MaxRAMPercentage=35`, `ExitOnOutOfMemoryError`** | Matches 2.4 (only `/tmp` is written), clean shutdown (C9), predictable memory (C10), and a crashed JVM is restarted instead of limping on | Defaults (root, writable FS): needlessly weaker |
| D11 | **Secrets only from the environment** (`ANTHROPIC_API_KEY`, JWT keys, DB passwords from the host shell or a git-ignored `.env`); add `.env` to `.gitignore` | Same model as today; nothing sensitive in images or Git | Compose `secrets:` files: better for shared hosts, but Spring reads them only with extra config (`configtree:`, shown in `docs/container-security.md` section 4). A candidate for the production setup |
| D12 | **Keep `JWT_ISSUER=http://localhost:8081` in containers** | It is a claim value, not a URL that gets called; changing it means changing it in every service and for every client at once | Set it to `http://user-service:8081`: purely cosmetic and breaks tokens issued by a host-run user-service |
| D13 | **No Docker log shipping; logs stay on stdout and go to Loki through OTLP** | Already correlated with traces; avoids double ingestion | Loki Docker driver or Promtail/Alloy tailing: duplicates, and loses the OTLP structured metadata |
| D14 | **Image naming `observability/<service>:local` for Compose builds**; versioned tags and a registry come with CI | Enough for local use; CI tagging (`git describe`, SHA) is a separate step | Push to a registry now: no registry is set up |
| D15 | **Spring Boot layered extraction** (`extract --layers`, run as `java -jar /app/app.jar`) (implemented) | Measured: a code change rebuilds, pushes and pulls a 61 KB layer instead of a 62 MB jar; the 62 MB dependency and 27 MB agent layers are reused. The extracted form also starts faster than the nested jar and is the layout CDS/AOT caches need (6, optional follow-ups) | Copy the fat jar (one 62 MB layer per change); `--launcher` (the `JarLauncher` layout; no benefit over `java -jar` here) |
| D16 | **Base images pinned by version tag and index digest** (`eclipse-temurin:27.0.1.1_4-jre-resolute@sha256:...`) (implemented) | Builds are repeatable, and a base image changes only in a reviewed commit. The tag documents the version; the multi-platform index digest still resolves per architecture | Floating tags (`27-jre`): silent changes. Digest only: unreadable. Updates need a manual or bot-driven bump (Renovate/Dependabot can do it) |

---

## 6. Implementation plan

Each step is small, reviewable and keeps the host workflow working. Run `./gradlew build` after each one.

0. **Done: externalized configuration.** `DB_HOST`/`DB_PORT` and `<SERVICE>_HTTP_PORT` placeholders; the services
   fall back to Compose's `<SERVICE>_DB_PASSWORD`; the default gateway/JWKS URLs follow the ports; Grafana admin
   credentials are variables; `.env.example`; ignore rules for `.env` and key files. `ApplicationConfigurationTest`
   in every service checks the host defaults and the overrides. No Spring profile (D7).
1. **Done: `.dockerignore`**, as an allow-list of the build inputs (measurements in 4.2). The C13 comment drift was fixed
   with 4.7.
2. **Done: Gradle task `dockerArtifacts`** per service (planned as `copyOtelAgent`): puts `app.jar`, the agent and
   `agent.properties` in `build/docker/`. `bootRun` keeps resolving the agent as before.
3. **Done: `Dockerfile`** as in 4.2. Verified: all four services build; user-service runs against Compose Postgres
   with `--read-only --tmpfs /tmp` and the agent attached; the gateway runs; both paths give identical jars; an amd64
   build on the arm64 machine runs.
4. **Done: `compose.app.yml`** as in 4.3 (a separate file instead of the planned profile, D2). Verified in both modes,
   see 4.3. The smoke test used curl through the gateway rather than every request in `http/*.http`.
5. **Done: docs:** README (Quick start option "everything in containers"), root AGENTS.md (commands,
   `compose.app.yml` rules), `.env.example` (`COMPOSE_FILE`, image variables).
6. **Optional follow-ups:** CI image build and push for both architectures;
   cAdvisor for container metrics (PLAN.md item 6); Class Data Sharing / AOT cache to shorten startup; a `jlink`
   runtime to shrink the image; reproducible layer digests. The files are reproducible, but a build without cache
   stamps `app.jar` and `otel/` with the build time, so their layers get new digests even when nothing changed (the
   62 MB dependency layer keeps its 1980 jar timestamps and is reused). Fix with `SOURCE_DATE_EPOCH` and BuildKit's
   `rewrite-timestamp=true`, or by normalizing timestamps in the `layers` stage.

---

## 7. Out of scope

- Kubernetes manifests and Helm charts, production topology (HA, object storage, long retention: PLAN.md item 9).
- TLS between services and service-to-service authentication (ADR-0008).
- Changing any application behaviour, endpoint, metric or configuration key.

---

## 8. Independent review (2026-12-14)

**Verdict: ready for the GitHub Actions work.** Building, testing, running and reusing the images works as designed. The
one blocker, the image scan on Linux (F1), was fixed after the review, as was the loss of traces (F2).

Reviewed: commit `2fcc82e`, from a fresh clone, with a separate Compose project, an empty BuildKit builder and new
volumes. Machine: Apple silicon, Docker 29.8.2, Compose 5.6.0. The review itself changed no code or configuration. **F1 and F2
were fixed the same day; the other findings are open.**

### 8.1 Verified results

| Area | Result |
|---|---|
| Build from source | user-service from nothing (no cached layers, Gradle or dependencies): 148 s. order-service after it: 34 s |
| Build from a prebuilt jar | 5 s, Gradle doesn't run in Docker. All files in `/app` are identical to the source build's. A missing `SERVICE` or jar stops the build with a clear message |
| Tests | `./gradlew build` from the clone: 371 tests, 0 failed, 0 skipped (Testcontainers ran) |
| Infrastructure-only mode | `make infra-up`, four `bootRun`s, smoke test passed, `make infra-down` |
| Container mode | `make stack-up BUILD=0` with new volumes: healthy after 59 s, including pulling the images. No restarts |
| Startup order | postgres → postgres-init → services → gateway, and Tempo and Prometheus → Collector, each after the previous one was healthy or done |
| API and database | Register, log in, create, read and cancel an order. Also 400, 401 (no token, forged token), 403, 409 and 503 (assistant without a key) as documented |
| Metrics | All four services in Prometheus. 22 rules healthy, no alert firing. Collector: no failed exports |
| Logs and traces | One trace covers all four services, with database spans. 6 log lines on stdout, the same 6 in Loki, every `trace_id`, `span_id` and `requestId` matching. Stdout is JSON only |
| Grafana 11.2.0 | Prometheus, Loki and Tempo answer through its data sources. 42 dashboard queries: no errors, 33 with data, 9 for events that didn't happen (timeouts, assistant calls, ...) |
| Non-root and restrictions | All four JVMs: UID 10001, no effective or bounding capabilities, `NoNewPrivs`, seccomp on. Writing to `/app` and `/etc` fails. `/tmp` is writable, and executable only in the gateway. No privileged container, no Docker socket, every port on `127.0.0.1` |
| Limits | The JVMs see their limits: 2/1/1/1 CPUs, maximum heap 35% of the memory limit, no swap |
| Heap exhausted | With a 24 MiB heap the JVM ends itself with exit code 3, which `on-failure` restarts |
| Graceful shutdown | order-service stopped with 5 requests running: all 5 answered 201, stopped after 7 s, exit code 143 |
| Restart | After SIGKILL to the JVM, Docker restarted it once, ready after about 20 s |
| PostgreSQL outage | The three services: readiness 503, liveness 200, no restarts, ready about 3 s after the database started. The gateway stayed ready |
| Hadolint, Compose | No findings; both configurations valid |
| Trivy, our images | 0 Critical, 0 High, 57 Medium, 5 Low per image, none with a fix, no secrets. **amd64 for the first time** (user-service, api-gateway): the same |
| amd64 | user-service and api-gateway ran under emulation in the stack and passed the smoke test. The gateway loaded Netty's epoll library from `/tmp`, so its `exec` exception is needed |
| Data after `stack-down` and `stack-up` | Users, orders, metrics and logs: kept. Recent traces: lost in the review, kept since F2 was fixed |

### 8.2 Reusing an image without rebuilding

**Confirmed, for jobs on the same CPU architecture.** The four images were built once, pushed to a local registry and
deleted locally. The stack then pulled them by digest and ran them with `--no-build`, and Trivy scanned the same digests.
A `docker save`/`docker load` round trip also kept the image ID (files of 198 to 263 MB).

- Configuration comes only from the environment, so the image that was tested is the one that can be deployed.
- **Pass on the digest or the saved file; never rebuild in a later job.** A rebuild has the same files but another digest
  (section 6, optional follow-ups).
- Later jobs need `BUILD=0` and `<SERVICE>_IMAGE`: `make stack-up` builds by default.
- An image built on an Apple machine is arm64. GitHub's standard Linux runners are amd64.

### 8.3 Findings

| # | Severity | Finding | Evidence | Suggested fix |
|---|---|---|---|---|
| F1 | **Fixed.** Was a blocker for the scan job | `validate_images.py scan` couldn't work on Linux as a normal user. Trivy ran as root without capabilities, so it could neither read the exported image (mode 600) nor write its report in a directory the runner owns. Docker Desktop's file sharing hid this | On a Linux Docker daemon (Docker in Docker, Alpine, UID 1001) the old script fails with `permission denied` | Done: `--cap-add DAC_OVERRIDE` for the Trivy container. There, `make image-scan` now passes, also when a report already exists |
| F2 | **Fixed.** Was medium | **`stack-down` lost recent traces**, although the README says it keeps them. Tempo first wrote to `/var/tempo/wal`, which isn't on its volume | The smoke test's trace: 200 before, 404 after | Done: `storage.trace.wal.path: /tmp/tempo/wal` in `deploy/tempo/tempo.yaml`. A trace now survives `stack-down` and `stack-up`, and a SIGKILL to Tempo |
| F3 | Medium, security | **The third-party images have many known vulnerabilities** (8.4), and are pinned by tag only, so their content can change | Trivy | Upgrade them one at a time, with digests. Until then keep the ports on loopback |
| F4 | Low | Postgres, Prometheus, Tempo, Grafana and Alertmanager have no memory limit | `docker inspect` | Add limits from measurements |
| F5 | Low | Dashboards edited in Grafana and silences in Alertmanager are lost with the container: neither has a volume | By reading | Accept, and say so in the README |
| F6 | Low, security | Services start with the public default passwords, and user-service with temporary signing keys (R10), in any environment. Fine here, dangerous in a shared one | By reading | Refuse to start without them outside `local`, before any deployment |
| F7 | Low | The `macbook` scrape target needs node_exporter on the host. On a Linux runner the name doesn't resolve and the target is down. No alert uses it | By reading | Remove it or make it optional |
| F8 | Low | With the prebuilt path, nothing checks that the jar belongs to `SERVICE`. A mix-up gives a working image with the wrong `service.name` | By reading | Derive both from one variable in CI, as `make image-build-from-jar` does |

**Unnecessary complexity:** nothing that should block or be rewritten.

- `make image-scan` refreshes the Trivy databases once per service; one call for all images would do.
- This document mixes the state before the work (sections 1 to 3), the design and the results, and repeats parts of the
  four other container documents. Sections 1 to 3 could be archived.

### 8.4 Third-party images

Distinct CVEs, Trivy database of 2026-12-14, arm64. Not analysed one by one; almost all have a fix in a newer version.

| Image | Critical | High |
|---|---|---|
| `grafana/grafana:11.2.0` | 7 | 80 |
| `otel/opentelemetry-collector-contrib:0.116.1` | 7 | 79 |
| `grafana/tempo:2.6.1` | 3 | 74 |
| `prom/prometheus:v2.54.1` | 3 | 56 |
| `prom/alertmanager:v0.27.0` | 2 | 49 |
| `postgres:16-alpine` | 1 | 25 |
| `grafana/loki:3.7.9` | 0 | 3 |

### 8.5 Not verified

- **A GitHub runner.** Everything ran in Docker Desktop, except the checks for F1: there `image-scan`, `image-lint` and
  `compose-validate` passed on a Linux daemon. Builds and the stack itself haven't run on a Linux host.
- amd64 on real hardware, and amd64 images of order- and product-service.
- Free disk space on a runner: Trivy's databases alone take 3.6 GB.
- Clicking from a trace to its logs and back in Grafana's UI. Only the queries behind it were run.
- The assistant with a real API key, long-running load and memory leaks.
- Builds while Maven Central or `snapshot.ubuntu.com` is down. Both are needed without a cache.

### 8.6 Before and during the CI work

1. **Done:** F1 and F2.
2. **Soon, not blocking:** F3.
3. **In the CI design:** build each image once, per architecture, and pass on its digest or file (8.2). `make` exits with 2
   for every failure, so call `validate_images.py` directly where 1 (findings) and 2 (check didn't work) must differ.
