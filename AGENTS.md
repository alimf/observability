# AGENTS.md

Guidance for AI coding agents (Claude Code, Codex, Cursor, Copilot, …). `CLAUDE.md` imports this file.

## What this is

Gradle multi-module microservices (gateway, user, order, product) built to exercise a local OpenTelemetry stack:
OTLP → Collector → Tempo, Prometheus, Loki, Grafana. Payment is simulated with random failures (`PAYMENT_FAILURE_RATE`).
Architecture diagram and API table: `README.md`.

## Commands

```bash
docker compose up -d                                   # infrastructure only
./gradlew :services:<name>:bootRun                     # gateway :8080, user :8081, order :8082, product :8083
docker compose -f docker-compose.yml -f compose.app.yml up -d --build   # everything in containers
make                                                   # lists the Docker targets: image-*, infra-*, stack-*
make stack-up stack-smoke                              # everything in containers, then test API and telemetry
./gradlew build                                        # compile + test
./gradlew test                                         # H2; no Compose needed
./gradlew :services:order-service:test --tests 'org.alim.order.service.OrderServiceTest'
```

No linter or formatter is configured.

## Stack

- JDK 27 only, Spring Boot 4.2, Spring Cloud 2026.0, Spring AI 2.1 (BOM: add starters without versions).
- Jackson 3: `tools.jackson.*`; annotations stay `com.fasterxml.jackson.annotation`.
- Boot 4 is modular: `spring-boot-starter-flyway`, `-aspectj`, `-webmvc-test`; Resilience4j via
  `resilience4j-spring-boot4` (pinned, not in Boot's BOM).

## Rules (most specific wins)

1. `.claude/rules/`: Claude Code loads these automatically. **Other agents: read the matching file before editing.**

   | File                 | When you touch                       |
   |----------------------|--------------------------------------|
   | `change-workflow.md` | anything                             |
   | `java-code-style.md` | `*.java`                             |
   | `api-design.md`      | `api/`, the gateway, `http/`         |
   | `persistence.md`     | migrations, `domain/`, repositories  |
   | `observability.md`   | metrics, clients, `deploy/`, Compose |
   | `testing.md`         | `src/test/`                          |

2. Module `AGENTS.md` (`services/<name>/`, `libs/common/`): read before changing that module.
3. Existing code: copy the nearest example before inventing a pattern.

Changing a convention → update the file that states it in the same change. Edit `AGENTS.md`, never `CLAUDE.md`.

## Architecture

- `libs/common`: shared platform for servlet services (security, `ProblemDetail` errors, request IDs, OTel).
- `api-gateway`: WebFlux, **not** on `libs/common`, no auth; services enforce auth themselves.
- `user-service` is the identity provider (RS256 JWT, JWKS). Roles are in the `roles` claim.
- `product-service` is package-by-feature DDD; user/order are layer-first.
- Before adding a service, inter-service call or endpoint, read `docs/architecture/service-boundaries.md`.
- Follow accepted ADRs (`docs/adr/`). Contradicting one needs a superseding ADR in the same change. Never add an
  inter-service dependency or read another service's database without an ADR.

## Critical invariants

- `docker-compose.yml` stays infrastructure-only; services live in `compose.app.yml`.
- Run a service on the host **or** in a container, never both (traffic and telemetry split).
- Secrets enter at run time only, never via `ARG`/`ENV`/`COPY`. Never `privileged` or the Docker socket.
- New env var → `application.yaml`, `.env.example`, README table (and `compose.app.yml` if containers need it).
  Port variables end in `_HTTP_PORT`.
- Health groups never include external systems (downstream services, Collector, circuit breakers).
- Connection pools across all services must fit PostgreSQL's 100 connections.
- `JWT_ISSUER`/`JWT_AUDIENCE` must match in user-service and every resource server.
- After changing the `Dockerfile`, base images or dependencies: `python3 scripts/validate_images.py all`.
- Container details (limits, timeouts, hardening, networks): `docs/dockerization.md` and related `docs/` files.

## Prompt log

- Claude Code logs prompts automatically via a hook. Don't append them yourself.
- **Other agents:** record each user prompt verbatim at the start of the turn:
  `python3 scripts/prompts.py add <agent>-<YYYY-MM-DD> <<'EOF'` … `EOF`.
  Skip git-only and Docker-housekeeping prompts.
- Never edit `prompts/` entries by hand. Never paste secrets into prompts. Details: `prompts/README.md`.
- Commits end with `Prompt: prompts/<file>.md#<HHMM>` (one per prompt, before `Co-Authored-By`).
  PRs get a `## Prompts` section with SHA permalinks.

## Git

After merging a PR, delete merged branches (local and `origin`) without asking: `git branch -d`, then
`git push origin --delete`, then `git fetch --prune`. Never delete an unmerged branch.