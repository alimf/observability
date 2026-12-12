# Change workflow (always applies)

How to add or refactor code in this repo. Topic rules in this folder and each module's `AGENTS.md` add detail.

## Before changing code

- Read the module's `AGENTS.md` (`services/<name>/AGENTS.md`, `libs/common/AGENTS.md`).
- Read one existing example of what you are adding (controller, entity, migration, test). Copy its shape; don't
  invent a new pattern.
- Find the blast radius: grep `services/`, `libs/`, `deploy/`, `http/` and `README.md` for the class, metric name,
  error `code`, config key or route you touch.
- Put a change in the module that owns it. A service never reaches into another service's code or database.
- `libs/common` is only for code every servlet service needs, not code two services happen to share today.

## Scope

- Do what was asked. Don't reformat, rename or "tidy" unrelated code in the same change.
- Indentation is mixed 2/4 spaces in places: use 4 in new code and only fix the lines you touch.
- A refactor changes no behaviour: same HTTP status, body shape, error `code`, metric names, log fields, span names
  and config keys. If one has to change, say so and update every consumer (see "Contracts" below).
- No new dependencies, frameworks or modules without asking.
- Versions come from the BOMs. Pin a version only for a dependency no BOM manages.
- No speculative abstraction:
  - No interface with one implementation, unless it is a seam tests need (like `PaymentClient`) or a domain port
    (product-service).
  - No generic base classes, no "utils" packages.

## Contracts that other files depend on

Changing one of these is a breaking change. Update its consumers in the same change, or don't change it:

| Contract | Consumers |
|---|---|
| Routes and response/request JSON | `services/api-gateway` routes, `http/*.http`, README API table, tests |
| ProblemDetail `code` values | clients, tests, `http/*.http` |
| Meter names and attributes, Resilience4j instance names | `deploy/prometheus/` (`alerts.yml`, `recording-rules.yml`, `tests/`), `deploy/grafana/dashboards/*.json` |
| `service.name` / Gradle project names | Prometheus `job` label in alerts, Loki `service_name` |
| JWT claims, `JWT_ISSUER`, `JWT_AUDIENCE` | user-service (issuer) and every resource server |
| Env vars and `app.*` config keys | `application.yaml` defaults, `.env.example`, `docker-compose.yml`, `compose.app.yml`, README |
| Applied Flyway migrations | never edit one, add a new version |

## Definition of done

1. `./gradlew build` passes (or at least `./gradlew :<module>:test` for a one-module change). If you could not run
   it, say so and don't call the work done.
2. New behaviour has a test. A bug fix has a test that failed before the fix.
3. Docs follow the code:
   - Module `AGENTS.md`: an invariant or design decision changes.
   - Root `AGENTS.md`: a cross-cutting contract changes.
   - README: an endpoint, env var or command changes.
   - `http/*.http`: an endpoint changes.
4. No secrets, keys or tokens in code, config defaults, tests or logs.

## Asking vs deciding

- **Decide yourself:** naming, file placement and test shape, by following existing code.
- **Ask first:** breaking a contract above, adding a dependency, changing security behaviour (auth, ownership, open
  paths), deleting data or migrations.
