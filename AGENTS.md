# AGENTS.md

Guidance for AI coding agents (Claude Code, Codex, Cursor, Copilot, ...) working in this repository. It is
tool-neutral; `CLAUDE.md` imports it. Modules have their own `AGENTS.md` with module-specific rules.

## What this is

A Gradle multi-module microservice sample (API gateway, user service, order service) whose real purpose is to exercise
a local observability stack: vendor-neutral OpenTelemetry (OTLP) traces/metrics/logs through an OTel Collector to
Tempo, Prometheus and Loki, Grafana dashboards, and Alertmanager alerts. Payment is simulated (`SimulatedPaymentClient`:
10% decline rate by default, `PAYMENT_FAILURE_RATE`; 20–150 ms latency) so failures, retries, and
circuit-breaker trips actually happen. See README.md for the architecture diagram and API table.

## Commands

```bash
docker compose up -d                 # Postgres, OTel Collector, Prometheus, Alertmanager, Tempo, Loki, Grafana (infrastructure only)
./gradlew :services:user-service:bootRun    # :8081 (needs Postgres from compose)
./gradlew :services:order-service:bootRun   # :8082 (needs Postgres; fetches JWKS from user-service lazily)
./gradlew :services:product-service:bootRun # :8083 (needs Postgres; product catalogue, OpenAPI at /swagger-ui.html)
./gradlew :services:api-gateway:bootRun     # :8080
docker build --build-arg SERVICE=user-service -t observability/user-service:local .   # container image (Dockerfile)
docker compose -f docker-compose.yml -f compose.app.yml up -d --build   # everything in containers (instead of bootRun)
./gradlew build                      # compile + test everything
./gradlew test                       # all tests; in-memory H2, no compose services needed (product-service's
                                     # PostgreSQL Testcontainers tests run when Docker is up, else they're skipped)
./gradlew :services:order-service:test --tests 'org.alim.order.service.OrderServiceTest'
./gradlew :services:order-service:test --tests 'org.alim.order.service.OrderServiceTest.someMethod'
```

There is no linter/formatter configured.

JDK 27 is the only JDK: it runs Gradle (wrapper 9.9.4; Gradle runs on 27 since 9.8), is the toolchain, and
`options.release = 27` (set once in the root `build.gradle`); the Docker builder and runtime use it too. Stack: Spring Boot 4.2 (Spring
Framework 7.1, Jackson 3 — `tools.jackson.*`, annotations stay `com.fasterxml.jackson.annotation`), Spring Cloud
2026.0 (Gateway 5.1, routes under `spring.cloud.gateway.server.webflux.*`), Spring AI 2.1 BOM imported (add
`org.springframework.ai:*` starters without versions). Boot 4 is modular: Flyway needs `spring-boot-starter-flyway`
(plain `flyway-core` is not auto-configured), AOP is `spring-boot-starter-aspectj`, MockMvc tests need
`spring-boot-starter-webmvc-test`, Resilience4j is `resilience4j-spring-boot4` (version pinned; not in its BOM).
Lombok is pinned in the root `build.gradle`; JDK 27 needs Lombok ≥ 1.18.48.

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
- `docs/dockerization.md` (*Proposed*): current build/runtime requirements and the plan for containerizing the
  services (opt-in `compose.app.yml`, host `bootRun` workflow unchanged). Read it before adding a Dockerfile or
  touching container configuration.
- `docs/instrumentation-strategy.md` (*Accepted*, ADR-0009): instrumentation inventory, gaps, and the
  OpenTelemetry-versus-Micrometer ownership matrix (OTel stays primary; Micrometer meters exported only through the
  agent's bridge, allow-listed), plus the validation results (§10). Read it before adding a meter, exporting another
  Micrometer meter or touching metric dependencies.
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
- Git operations are not recorded: `!git`/`!gh` shell commands, git slash commands (`/ship`, `/steward`, ...) and
  prompts that only ask for git work ("commit and push", "open a PR", "merge the PR", "delete the branch"), also after
  a short follow-up of up to three words ("yes fix the test, then commit, push and open a PR"). A prompt that asks for
  more work than that is kept whole. `is_git_operation` in the script decides; other agents skip the same
  prompts.
- Local-environment housekeeping is not recorded either: `!docker` commands, prompts that only stop or remove Docker
  things ("stop the containers", "remove the images too", "prune the build cache too"; at most one other word), and
  a bare confirmation right after one ("yes remove them"). They change no project file, so no commit points at them.
  `is_housekeeping` in the script decides. Code work that mentions such a word ("remove the cache from
  ProductService") is kept.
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
- **After merging a PR, delete branches without asking**: the PR's branch and every other branch already merged into
  `main`, locally and on `origin`. Switch to `main` and pull first (stash uncommitted work around the switch), delete
  with `git branch -d` (it refuses unmerged branches, so unmerged work is never lost), run
  `git push origin --delete <branch>` for those still on GitHub, then `git fetch --prune`. Never delete an unmerged
  branch this way.

## Architecture

Modules (root `build.gradle` applies the shared Java/Lombok/test config; `services/*` get the Boot plugin, `libs/*` are
`java-library`). Package roots: `org.alim.common`, `org.alim.user`, `org.alim.order`, `org.alim.product`, `org.alim.gateway`.

Each module has its own `AGENTS.md` with its invariants. Read it before
changing the module. Summary:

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
  path to user/order/product service (`USER_SERVICE_URL`, `ORDER_SERVICE_URL`, `PRODUCT_SERVICE_URL`), `RequestIdFilter` ensures `X-Request-Id`. No
  auth at the gateway; services enforce it themselves.

### Cross-cutting coupling to keep in sync

- **Container image**: one root `Dockerfile` for every service (`--build-arg SERVICE=<Gradle project name>`), fed by
  the Gradle task `dockerArtifacts` (`build/docker/`: `app.jar`, the agent, `agent.properties`) from source or as a
  prebuilt context. `.dockerignore` is an allow-list: a new build input (e.g. a root `gradle.properties`) must be
  added to it. Base images are pinned by tag and digest; bump both together. Details in `docs/dockerization.md`.
- **Containers in Compose**: `compose.app.yml` adds the four services on top of `docker-compose.yml`, which stays
  infrastructure-only (never add the services there, and don't name the file `docker-compose.override.yml`, which
  Compose loads automatically). Inside it, addresses are Compose service names, hard-coded, never read from `.env`
  (that holds the host-run `localhost` values) and never `host.docker.internal`. Optional settings are valueless
  `VAR:` entries, so an unset variable keeps the application default. A new environment variable that containers
  need goes into `compose.app.yml` too. Images are `${<SERVICE>_IMAGE:-observability/<service>:local}`, built locally
  or supplied as a digest reference (`up --no-build`). `OTEL_SERVICE_NAME` comes from the image (`SERVICE`), so the
  Prometheus `job` stays the Gradle project name. Run a service either on the host or in a container: a `bootRun` on
  a port the container publishes still starts (wildcard bind) and splits traffic and telemetry between two
  instances (`docs/dockerization.md` 4.7).
- **Compose networking**: containers reach each other only by service name, on four networks (`apps`, `data`,
  `telemetry`, `monitoring`; `docs/dockerization.md` 4.5). Put a new service only on the networks it talks over, and
  a service that needs a new peer on that peer's network. Never add `container_name`, fixed IPs or host networking.
  Publish a port only for host access, always as `127.0.0.1:<port>:<port>`.
- **Externalized configuration**: environment-specific settings are `${VARIABLE:host-default}` placeholders in each
  `application.yaml` (`DB_HOST`/`DB_PORT`, `<SERVICE>_DB_PASSWORD`, `<SERVICE>_HTTP_PORT`, `*_SERVICE_URL`,
  `USER_SERVICE_JWKS_URI`), so a host run needs no variables. `.env.example` documents them all; `.env` is git-ignored.
  Add a new variable to `application.yaml`, `.env.example` and the README table together. Port variables end in
  `_HTTP_PORT`, never `<SERVICE>_PORT` (Kubernetes sets those). There is no Docker Spring profile: containers differ
  only in host names, which are plain variables (`docs/dockerization.md`).
- **Health probes**: each service's `management.endpoint.health.group.*` defines `liveness` (the process only, never an
  external system) and `readiness` (plus the service's own `db`; nothing else). Compose healthchecks use readiness;
  Kubernetes would use liveness for liveness and startup probes. Don't add a downstream service, the Collector or a
  circuit breaker to either group (`docs/dockerization.md` 4.6). `HealthProbesTest` in each service guards this.
  Compose healthchecks may only use tools that exist in the image; keep them bounded (`start_period`, `retries`) and
  express ordering with `depends_on` conditions, never sleeps.
- **JWT contract**: `JWT_ISSUER` and `JWT_AUDIENCE` must be identical in user-service (`app.jwt.*`) and every resource
  server (`spring.security.oauth2.resourceserver.jwt.issuer-uri/audiences`), and tokens carry roles in the `roles` claim
  that `libs/common` maps to `ROLE_*`.
- **Metric names** are referenced in Prometheus form (OTLP translation: dots → underscores, counters `_total`, unit
  `s` → `_seconds`) by
  `deploy/prometheus/alerts.yml`, `deploy/prometheus/recording-rules.yml` (unit-tested in `deploy/prometheus/tests/`)
  and `deploy/grafana/dashboards/*.json` (orders, runtime). Renaming a meter or the
  `paymentClient` Resilience4j instance breaks alerts/dashboards. Alerts also depend on the Prometheus `job` label,
  which is the OTel `service.name` (= Gradle project name via `OTEL_SERVICE_NAME` in `bootRun`): `api-gateway`,
  `user-service`, `order-service`, `product-service`. `ServiceDown` uses `absent_over_time(target_info{job=...})` because pushed
  metrics have no `up` series.
- **Schema**: each service owns its own database and Flyway migrations (`src/main/resources/db/migration`, naming
  `V1.001__...sql`) in `user_schema` / `order_schema` inside `user_db` / `order_db`. Databases and login roles are
  created by `deploy/postgres/init-databases.sql`, run by the one-shot `postgres-init` Compose service on every `up`
  (idempotent: creates missing roles/databases, resets role passwords from `USER_DB_PASSWORD`/`ORDER_DB_PASSWORD`,
  defaults = role names = the services' `DB_PASSWORD` defaults). It is not in `docker-entrypoint-initdb.d`, so it
  also works on volumes created before it existed; keep it idempotent.
  Hibernate runs with `ddl-auto: validate`, so entity changes need a matching new migration.
- **Tests**: each service's `src/test/resources/application.yaml` *shadows* (does not merge with) its main
  `application.yaml`, because they share a file name. It sets H2 in PostgreSQL mode and `ddl-auto: create-drop`,
  and anything else the test context needs (e.g. order-service's `jwk-set-uri`). product-service instead uses
  `ddl-auto: validate` with `DATABASE_TO_LOWER=TRUE`, so its tests run the real Flyway migrations, and it adds
  PostgreSQL Testcontainers tests. Order controller tests mock `PaymentClient` with `@MockitoBean` because the real
  one fails 10% of calls at random.

## Local stack wiring

Telemetry is vendor-neutral OpenTelemetry end to end. Code uses only the OTel **API** (`libs/common` exposes it; no
Micrometer registry, tracing bridge or exporter dependencies). Library Micrometer meters (Logback, Hikari timeouts,
Resilience4j, Spring Data, scheduled tasks, Spring AI, Tomcat threads) reach the same pipeline through the agent's
Micrometer bridge (`otel.instrumentation.micrometer.enabled`), limited by the `management.metrics.enable.*`
allow-list in `libs/common` and the gateway (ADR-0009; ownership per family in `docs/instrumentation-strategy.md`
§11). The **SDK** is the OpenTelemetry Java agent, resolved by the `otelAgent` Gradle
configuration in the root `build.gradle` and attached by each service's `bootRun` together with
`deploy/otel/agent.properties` (OTLP http/protobuf for traces, metrics, logs, to the agent's default
`http://localhost:4318`; the container image bakes in the same file, so keep it environment-independent; standard
`OTEL_*` env vars override, e.g. `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_TRACES_SAMPLER=parentbased_traceidratio` +
`OTEL_TRACES_SAMPLER_ARG`). HTTP server/client, JDBC, Hikari, JVM and Logback instrumentation all come from the agent;
tests and plain `java -jar` runs have no agent, so the API is a no-op there.

The OTel Collector (`deploy/otel/collector.yaml`) is the only thing that knows the backends: traces → Tempo (OTLP),
metrics → Prometheus' OTLP receiver (`--enable-feature=otlp-write-receiver` on 2.x, no scrape jobs for the services;
Prometheus scrapes only the Collector's own metrics, `otel-collector:8888`), logs → Loki's
`/otlp` endpoint. To change a backend, edit a collector exporter. Its `filter/metric-ownership` processor drops two
agent metrics that would otherwise be duplicates or probe noise: the gateway's HTTP client timer, and HTTP server data
points of `/actuator/**` routes (ADR-0010). Don't build dashboards on them. Every metric has one owner
(`docs/instrumentation-strategy.md` §12.3). Grafana (:3000, anonymous viewer) is provisioned
from `deploy/grafana/provisioning` (Loki `trace_id` derived field → Tempo; Tempo span → Loki logs). Alertmanager's
receiver is intentionally empty. Logs are also ECS JSON on the console (Spring Boot's `StructuredLogEncoder`); the
agent's Logback appender sends the same records over OTLP with `trace_id`/`span_id` and the MDC `requestId` attribute.

Loki: indexed labels come from OTLP resource attributes (`service_name`, `deployment_environment_name`, ...);
`trace_id`/`span_id`/`requestId` are structured metadata, so query them as
`{service_name="order-service"} | trace_id="..."`, never as stream selectors. Loki's image is distroless (no Compose
healthcheck; use `curl localhost:3100/ready`; collector readiness is `localhost:13133`). Tempo needs the `tempo-init`
service to chown its volume (Tempo runs as UID 10001).
