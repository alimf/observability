# AGENTS.md

Guidance for AI coding agents (Claude Code, Codex, Cursor, Copilot, ...) working in this repository. It is
tool-neutral; `CLAUDE.md` imports it. Modules have their own `AGENTS.md` with module-specific rules.

## What this is

- A Gradle multi-module microservice sample: API gateway, user service, order service and product service.
- Its real purpose is to exercise a local observability stack: vendor-neutral OpenTelemetry (OTLP) traces, metrics and
  logs through an OTel Collector to Tempo, Prometheus and Loki, with Grafana dashboards and Alertmanager alerts.
- Payment is simulated (`SimulatedPaymentClient`: 10% decline rate by default, `PAYMENT_FAILURE_RATE`; 20–150 ms
  latency), so failures, retries and circuit-breaker trips actually happen.
- README.md has the architecture diagram and the API table.

## Commands

```bash
docker compose up -d                 # Postgres, OTel Collector, Prometheus, Alertmanager, Tempo, Loki, Grafana (infrastructure only)
./gradlew :services:user-service:bootRun    # :8081 (needs Postgres from compose)
./gradlew :services:order-service:bootRun   # :8082 (needs Postgres; fetches JWKS from user-service lazily)
./gradlew :services:product-service:bootRun # :8083 (needs Postgres; product catalogue, OpenAPI at /swagger-ui.html)
./gradlew :services:api-gateway:bootRun     # :8080
docker build --build-arg SERVICE=user-service -t observability/user-service:local .   # container image (Dockerfile)
docker compose -f docker-compose.yml -f compose.app.yml up -d --build   # everything in containers (instead of bootRun)
make                                 # lists the Docker targets: image-*, infra-*, stack-*
make stack-up stack-smoke            # everything in containers, then test the API and its telemetry
./gradlew build                      # compile + test everything
./gradlew test                       # all tests; in-memory H2, no compose services needed (product-service's
                                     # PostgreSQL Testcontainers tests run when Docker is up, else they're skipped)
./gradlew :services:order-service:test --tests 'org.alim.order.service.OrderServiceTest'
./gradlew :services:order-service:test --tests 'org.alim.order.service.OrderServiceTest.someMethod'
```

There is no linter/formatter configured.

### Stack

- **JDK 27 only:** it runs Gradle (wrapper 9.9.4; Gradle runs on 27 since 9.8), is the toolchain and
  `options.release = 27` (set once in the root `build.gradle`), and is used by the Docker builder and runtime.
- **Spring Boot 4.2:** Spring Framework 7.1, Jackson 3 (`tools.jackson.*`; annotations stay
  `com.fasterxml.jackson.annotation`).
- **Spring Cloud 2026.0:** Gateway 5.1, routes under `spring.cloud.gateway.server.webflux.*`.
- **Spring AI 2.1:** BOM imported; add `org.springframework.ai:*` starters without versions.
- **Lombok:** pinned in the root `build.gradle`; JDK 27 needs Lombok ≥ 1.18.48.

Boot 4 is modular, so pick the right starter:

| Need | Dependency |
|---|---|
| Flyway | `spring-boot-starter-flyway` (plain `flyway-core` is not auto-configured) |
| AOP | `spring-boot-starter-aspectj` |
| MockMvc tests | `spring-boot-starter-webmvc-test` |
| Resilience4j | `resilience4j-spring-boot4` (version pinned; not in Boot's BOM) |

## Conventions for adding or refactoring code

The conventions are layered, from general to specific. When two layers disagree, the more specific one wins:

1. **Project-wide rules** in `.claude/rules/` (plain Markdown; the YAML front matter only tells Claude Code when to
   load them). Claude Code loads them automatically. **Other agents: read the matching files before you edit:**

   | Rule file | Read it when you touch |
   |---|---|
   | `.claude/rules/change-workflow.md` | anything (scope, contracts, definition of done) |
   | `.claude/rules/java-code-style.md` | `*.java` (layering, naming, Lombok, logging) |
   | `.claude/rules/api-design.md` | `api/` packages, the gateway, `http/` (REST, ProblemDetail codes, ownership) |
   | `.claude/rules/persistence.md` | migrations, `domain/`, repositories (Flyway, entities, transactions) |
   | `.claude/rules/observability.md` | metrics, clients, `deploy/`, compose (OTel API, meter names, alert sync) |
   | `.claude/rules/testing.md` | `src/test/` |

2. **Module rules** in `services/<name>/AGENTS.md` and `libs/common/AGENTS.md`: that module's invariants and design
   decisions. Read the module's file before changing it.
3. **Existing code** in the same module. Copy the nearest example before inventing a pattern.

When you change a convention or an invariant, update the file that states it in the same change. Edit `AGENTS.md`
files, never the `CLAUDE.md` stubs that import them.

## Architecture decisions (`docs/`)

- `docs/architecture/service-boundaries.md`: bounded contexts, data ownership, aggregates, dependency rules and API
  contracts for User, Product, Inventory and Order. Read it before adding a service, an inter-service call, or an
  endpoint.
- `docs/dockerization.md` (*Proposed*, but its plan is implemented): the image, `compose.app.yml`, networks, health
  checks and telemetry in containers, with the reasons. Read it before touching the `Dockerfile`, Compose files or
  container configuration.
- `docs/resource-sizing.md`: measured CPU, memory, heap and pool sizing of the containers. Read it before changing limits,
  JVM flags or pool sizes.
- `docs/container-security.md`: container restrictions, Actuator exposure, secret injection and the justified exceptions.
  Read it before changing users, capabilities, mounts or secrets.
- `docs/image-validation.md`: Hadolint and Trivy checks, tool pins, open findings and how to update the images. Read it
  before changing the `Dockerfile`, base images or scanner versions.
- `docs/container-lifecycle.md`: graceful shutdown, restart policies, observed behaviour when PostgreSQL or telemetry is
  down, and known resilience limitations. Read it before changing timeouts, pools or restart policies.
- `docs/instrumentation-strategy.md` (*Accepted*, ADR-0009 and ADR-0010): OpenTelemetry stays primary; Micrometer meters
  are exported only through the agent's bridge, allow-listed. Final ownership matrix in §12.3, rules, alerts and
  validation in §13. Read it before adding a meter, exporting another Micrometer meter or touching metric
  dependencies.
- `docs/adr/`: Architecture Decision Records. Follow accepted ADRs. A change that contradicts one needs a new,
  superseding ADR in the same change (see `docs/adr/README.md`). ADRs marked *Proposed* are the default plan but
  aren't confirmed yet: say so when you rely on one.
- Never add a dependency between services, or read another service's database, without an ADR (ADR-0003, ADR-0004).

## Prompt log (`prompts/`)

Every prompt the user submits to an AI agent in this project is recorded in `prompts/`, one Markdown file per session
(`<YYYY-MM-DD>-<session>.md`) and an index in `prompts/README.md`. `scripts/prompts.py` is the only writer:

- **Claude Code:** automatic. A `UserPromptSubmit` hook in `.claude/settings.json` runs
  `scripts/prompts.py record` on every prompt. Don't append prompts yourself; that would duplicate them.
- **Other agents:** at the start of each turn, record the user's prompt exactly as written (not a summary), with one
  session name per conversation:
  `python3 scripts/prompts.py add <agent>-<YYYY-MM-DD> <<'EOF'` … prompt … `EOF`.
- Not recorded (the script decides; other agents skip the same prompts):
  - **Git operations** (`is_git_operation`): `!git`/`!gh` shell commands, git slash commands (`/ship`, `/steward`, ...)
    and prompts that only ask for git work ("commit and push", "open a PR", "delete the branch"), also after a short
    follow-up of up to three words ("yes fix the test, then commit, push and open a PR"). A prompt that asks for more
    work than that is kept whole.
  - **Docker housekeeping** (`is_housekeeping`): `!docker` commands, prompts that only start, stop or remove Docker
    things ("stop the containers", "prune the build cache too"; at most one other word), and a bare confirmation
    right after one ("yes remove them"). They change no project file. Code work that mentions such a word ("remove
    the cache from ProductService") is kept.
- `rebuild` can't recover long pasted texts that Claude Code no longer stores (they become placeholders), so don't
  use it to apply a new filter to existing files: check its diff first.
- **Link commits and PRs to their prompts**, so work can be traced back to what was asked:
  - Every commit message ends with one `Prompt: prompts/<session file>.md#<HHMM>` trailer per prompt that led to
    the change, before `Co-Authored-By`. `#<HHMM>` is the anchor GitHub makes from the prompt's `## HH:MM` heading
    (`#1638`; a repeated time in the same file gets `-1`, `-2`, ...). Find a prompt's commits with
    `git log --grep 'prompts/<session file>.md#<HHMM>'`.
  - Every PR description has a `## Prompts` section: one permalink per prompt
    (`https://github.com/<owner>/<repo>/blob/<commit sha>/prompts/<session file>.md#<HHMM>`, a SHA so the link
    survives branch deletion) with the prompt's first line.
  - Git-only prompts ("commit and push", ...) aren't in the log, so they aren't referenced.
- Never edit, reorder or delete existing entries by hand. To regenerate Claude Code sessions from its local log,
  run `python3 scripts/prompts.py rebuild` (other sessions' files are kept).
- The script redacts obvious secrets (API keys, tokens, private keys), but it is a safety net: never paste secrets
  into prompts. Commit `prompts/` changes together with the work they produced.

## Git workflow

- Commit messages and PR descriptions link to their prompts (see "Prompt log" above).
- **After merging a PR, delete branches without asking:** the PR's branch and every other branch already merged into
  `main`, locally and on `origin`.
  1. Switch to `main` and pull (stash uncommitted work around the switch).
  2. `git branch -d <branch>` (it refuses unmerged branches, so unmerged work is never lost).
  3. `git push origin --delete <branch>` for those still on GitHub.
  4. `git fetch --prune`.
- Never delete an unmerged branch this way.

## Architecture

- The root `build.gradle` applies the shared Java/Lombok/test config. `services/*` get the Boot plugin, `libs/*` are
  `java-library`.
- Package roots: `org.alim.common`, `org.alim.user`, `org.alim.order`, `org.alim.product`, `org.alim.gateway`.
- Each module's `AGENTS.md` holds its invariants. Read it before changing the module.

Summary:

- `libs/common` — auto-configured platform code for every servlet service: request logging (`X-Request-Id` → MDC),
  the `OpenTelemetry` bean, `GlobalExceptionHandler` (RFC 9457 `ProblemDetail` with `code`/`timestamp`), the default
  JWT resource-server `SecurityFilterChain` (`app.security.public-paths`, `roles` claim → `ROLE_*`) and
  `CurrentUser.id(jwt)`. Service advices are `@Order(0)` and don't extend `ResponseEntityExceptionHandler`.
- `services/user-service` (:8081) — registration, login (RS256 token), `/api/v1/users/me`, `/.well-known/jwks.json`.
  Identity provider for the system.
- `services/order-service` (:8082) — orders (`/api/v1/orders`, owner-scoped), simulated payment behind
  Retry/CircuitBreaker `paymentClient`, and the Spring AI order assistant (`POST /api/v1/chat`) with Session-API
  conversation memory.
- `services/product-service` (:8083) — Catalogue & Pricing (products, SKUs, categories, prices), with a
  package-by-feature DDD layout (`<feature>/{domain,application,api,infrastructure}`), unlike the layer-first
  user/order services. Products: `/api/v1/products` (public reads of sellable products, `ROLE_ADMIN` writes and
  lifecycle), documented with springdoc OpenAPI (`/v3/api-docs`). Categories and pricing are not built yet.
- `services/api-gateway` (:8080) — Spring Cloud Gateway server-webflux (does NOT depend on `libs/common`). Static routes by
  path to user/order/product service (`USER_SERVICE_URL`, `ORDER_SERVICE_URL`, `PRODUCT_SERVICE_URL`);
  `RequestIdFilter` ensures `X-Request-Id`. No auth at the gateway; services enforce it themselves.

### Cross-cutting coupling to keep in sync

**Container image** (details: `docs/dockerization.md` 4.2)

- One root `Dockerfile` for every service (`--build-arg SERVICE=<Gradle project name>`).
- Fed by the Gradle task `dockerArtifacts` (`build/docker/`: `app.jar`, the agent, `agent.properties`), from source or
  as a prebuilt context.
- `.dockerignore` is an allow-list: add every new build input (e.g. a root `gradle.properties`) to it.
- Base images are pinned by tag and digest; bump both together, and `OS_SNAPSHOT` (the date of the Ubuntu updates) with
  them.
- After changing the `Dockerfile`, a base image or dependencies, run `python3 scripts/validate_images.py all`
  (`docs/image-validation.md`). Fix High and Critical findings; accept one in `.trivyignore.yaml` only with a reason and
  an expiry date.

**Services in Compose** (`compose.app.yml`)

- It adds the four services on top of `docker-compose.yml`, which stays infrastructure-only. Never add the services
  there, and don't name the file `docker-compose.override.yml` (Compose loads that automatically).
- Addresses are Compose service names, hard-coded: never read from `.env` (that holds the host-run `localhost` values)
  and never `host.docker.internal`.
- Optional settings are valueless `VAR:` entries, so an unset variable keeps the application default.
- A new environment variable that containers need goes into `compose.app.yml` too.
- Images are `${<SERVICE>_IMAGE:-observability/<service>:local}`, built locally or supplied as a digest reference
  (`up --no-build`).
- `OTEL_SERVICE_NAME` comes from the image (`SERVICE`), so the Prometheus `job` stays the Gradle project name.
- Run a service either on the host or in a container. A `bootRun` on a port the container publishes still starts
  (wildcard bind) and splits traffic and telemetry between two instances (`docs/dockerization.md` 4.7).

**Container resources** (`docs/resource-sizing.md`)

- Every service has a CPU and a memory limit without swap (`<SERVICE>_CPU_LIMIT`, `<SERVICE>_MEMORY_LIMIT`). The JVM reads
  them; the heap is 35% of the memory limit (`MaxRAMPercentage` in the `Dockerfile`), never a fixed `-Xmx`.
- 200–320 MiB per service is outside the heap, about 100 MiB of it the OTel agent. Check that sum before changing a limit
  or the percentage.
- Re-measure with `scripts/measure_resources.py` after changing limits, JVM flags, pools, the agent or the JDK, and
  update the document. Don't present its numbers as production capacity.
- Connection pools of all services and instances must fit PostgreSQL's 100 connections.

**Container lifecycle** (`docs/container-lifecycle.md`)

- Keep this order when changing a timeout: wait for a DB connection (5 s) < gateway `response-timeout` (10 s) < shutdown
  phase (20 s) < Compose `stop_grace_period` (40 s). `ApplicationConfigurationTest` checks all but the last.
- The JVM must receive SIGTERM: exec-form `ENTRYPOINT`, no shell wrapper.
- Long-running containers use `restart: on-failure`, one-shot jobs none.
- Telemetry must never block startup, readiness or a request.

**Container hardening** (`docs/container-security.md`)

- Services run as UID 10001 with a read-only root filesystem, no capabilities, `no-new-privileges` and a tmpfs `/tmp`.
  Never add `privileged`, host namespaces or the Docker socket.
- Check what a container writes and needs before restricting or loosening it, and record every exception there.
- Infrastructure images get only the restrictions each one was checked with. Recheck on image updates, also on a fresh
  volume.
- Secrets enter at run time only: never `ARG`, `ENV` or `COPY`.
- Actuator: only `health` and `info` exist (`management.endpoints.access.default: none`; `ActuatorExposureTest`).

**Compose networking** (`docs/dockerization.md` 4.5)

- Containers reach each other only by service name, on four networks: `apps`, `data`, `telemetry`, `monitoring`.
- Put a new service only on the networks it talks over, and a service that needs a new peer on that peer's network.
- Never add `container_name`, fixed IPs or host networking.
- Publish a port only for host access, always bound to `127.0.0.1`.

**Externalized configuration**

- Environment-specific settings are `${VARIABLE:host-default}` placeholders in each `application.yaml` (`DB_HOST`/
  `DB_PORT`, `<SERVICE>_DB_PASSWORD`, `<SERVICE>_HTTP_PORT`, `*_SERVICE_URL`, `USER_SERVICE_JWKS_URI`), so a host run
  needs no variables.
- Add a new variable to `application.yaml`, `.env.example` and the README table together. `.env` is git-ignored.
- Port variables end in `_HTTP_PORT`, never `<SERVICE>_PORT` (Kubernetes sets those).
- There is no Docker Spring profile: containers differ only in host names, which are plain variables.

**Health probes** (`docs/dockerization.md` 4.6; guarded by `HealthProbesTest` in each service)

- `management.endpoint.health.group.*` defines two groups:
  - `liveness`: the process only, never an external system.
  - `readiness`: the process plus the service's own `db`, nothing else. The gateway has no database, so only the process.
- Don't add a downstream service, the Collector or a circuit breaker to either group.
- Compose healthchecks use readiness; Kubernetes would use liveness for liveness and startup probes.
- Compose healthchecks may only use tools that exist in the image. Keep them bounded (`start_period`, `retries`) and
  express ordering with `depends_on` conditions, never sleeps.

**JWT contract**

- `JWT_ISSUER` and `JWT_AUDIENCE` must be identical in user-service (`app.jwt.*`) and every resource server
  (`spring.security.oauth2.resourceserver.jwt.issuer-uri/audiences`).
- Tokens carry roles in the `roles` claim, which `libs/common` maps to `ROLE_*`.

**Metric names**

- Referenced in Prometheus form (dots → underscores, counters `_total`, unit `s` → `_seconds`) by
  `deploy/prometheus/alerts.yml`, `deploy/prometheus/recording-rules.yml` (unit-tested in `deploy/prometheus/tests/`)
  and `deploy/grafana/dashboards/*.json` (orders, runtime).
- Renaming a meter or the `paymentClient` Resilience4j instance breaks alerts and dashboards.
- Alerts depend on the Prometheus `job` label, which is the OTel `service.name` (= Gradle project name via
  `OTEL_SERVICE_NAME`): `api-gateway`, `user-service`, `order-service`, `product-service`.
- `ServiceDown` uses `absent_over_time(target_info{job=...})` because pushed metrics have no `up` series.

**Databases and schema**

| Service | Database / schema | Login role | Password variable |
|---|---|---|---|
| user-service | `user_db` / `user_schema` | `user_service` | `USER_DB_PASSWORD` |
| order-service | `order_db` / `order_schema` | `order_service` | `ORDER_DB_PASSWORD` |
| product-service | `product_db` / `product_schema` | `product_service` | `PRODUCT_DB_PASSWORD` |

- Passwords default to the role name. A per-process `DB_PASSWORD` overrides the variable for one service.
- Each service owns its Flyway migrations (`src/main/resources/db/migration`, naming `V1.001__...sql`). Hibernate runs
  with `ddl-auto: validate`, so entity changes need a matching new migration.
- `deploy/postgres/init-databases.sql` creates databases and roles and resets the role passwords. The one-shot
  `postgres-init` Compose service runs it on every `up`, so keep it idempotent.
- It is deliberately not in `docker-entrypoint-initdb.d`, so it also works on volumes created before it existed.

**Tests**

- Each service's `src/test/resources/application.yaml` *shadows* (does not merge with) its main `application.yaml`,
  because they share a file name. Anything the test context needs must be in it (e.g. order-service's `jwk-set-uri`).
- user-service and order-service: H2 in PostgreSQL mode with `ddl-auto: create-drop`.
- product-service: H2 with `DATABASE_TO_LOWER=TRUE` and `ddl-auto: validate`, so its tests run against the real Flyway
  migrations, plus PostgreSQL Testcontainers tests.
- Order controller tests mock `PaymentClient` with `@MockitoBean` because the real one fails 10% of calls at random.

## Local stack wiring

Telemetry is vendor-neutral OpenTelemetry end to end.

**In the services**

- Code uses only the OTel **API** (`libs/common` exposes it): no Micrometer registry, tracing bridge or exporter
  dependencies.
- The **SDK** is the OpenTelemetry Java agent, resolved by the `otelAgent` Gradle configuration in the root
  `build.gradle`. Each service's `bootRun` attaches it with `deploy/otel/agent.properties`.
- The agent covers HTTP server/client, JDBC, Hikari, JVM and Logback. Tests and plain `java -jar` runs have no agent,
  so the API is a no-op there.
- `agent.properties` sends traces, metrics and logs as OTLP http/protobuf to the agent's default
  `http://localhost:4318`. The container image bakes in the same file, so keep it environment-independent.
- Standard `OTEL_*` variables override it, e.g. `OTEL_EXPORTER_OTLP_ENDPOINT`, or
  `OTEL_TRACES_SAMPLER=parentbased_traceidratio` + `OTEL_TRACES_SAMPLER_ARG`.
- Library Micrometer meters (Logback, Hikari timeouts, Resilience4j, Spring Data, scheduled tasks, Spring AI, Tomcat)
  use the agent's Micrometer bridge (`otel.instrumentation.micrometer.enabled`), limited by the
  `management.metrics.enable.*` allow-list in `libs/common` and the gateway (ADR-0009).

**Collector** (`deploy/otel/collector.yaml`)

- The only thing that knows the backends. To change one, edit a Collector exporter.

  | Signal | Backend |
  |---|---|
  | Traces | Tempo (OTLP) |
  | Metrics | Prometheus' OTLP receiver (`--enable-feature=otlp-write-receiver` on 2.x) |
  | Logs | Loki's `/otlp` endpoint |

- `filter/metric-ownership` drops two agent metrics that would be duplicates or probe noise: the gateway's HTTP client
  timer, and HTTP server data points of `/actuator/**` routes (ADR-0010). Don't build dashboards on them.
- Every metric has one owner (`docs/instrumentation-strategy.md` §12.3).
- Readiness: `localhost:13133`.

**Prometheus and Alertmanager**

- No scrape jobs for the services. Prometheus scrapes only the Collector's own metrics (`otel-collector:8888`) and the
  host's node_exporter (job `macbook`).
- Alertmanager's receiver is intentionally empty.

**Grafana** (:3000, anonymous viewer)

- Provisioned from `deploy/grafana/provisioning`: Loki `trace_id` derived field → Tempo, Tempo span → Loki logs.

**Logs and Loki**

- Logs are ECS JSON on the console (Spring Boot's `StructuredLogEncoder`). The agent's Logback appender sends the same
  records over OTLP with `trace_id`/`span_id` and the MDC `requestId` attribute.
- Indexed labels come from OTLP resource attributes (`service_name`, `deployment_environment_name`, ...).
- `trace_id`/`span_id`/`requestId` are structured metadata: query `{service_name="order-service"} | trace_id="..."`,
  never as stream selectors.
- Loki's image is distroless, so it has no Compose healthcheck; use `curl localhost:3100/ready`.

**Tempo**

- Needs the `tempo-init` service to chown its volume (Tempo runs as UID 10001).
