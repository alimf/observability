# Change workflow (always applies)

How to add or refactor code in this repo. Topic rules in this folder and each module's `AGENTS.md` add detail.

## Before changing code

- Read the module's `AGENTS.md` (`services/<name>/AGENTS.md`, `libs/common/AGENTS.md`) and one existing example of
  the thing you are adding (controller, entity, migration, test). Copy its shape; don't invent a new pattern.
- Find the blast radius: grep for the class, metric name, error `code`, config key or route you touch, across
  `services/`, `libs/`, `deploy/`, `http/` and `README.md`.
- Put a change in the module that owns it. A service never reaches into another service's code or database.
  Only code every servlet service needs goes in `libs/common`, not code two services happen to share today.

## Scope

- Do what was asked. Don't reformat, rename or "tidy" unrelated code in the same change. Indentation is mixed
  2/4 spaces in places: use 4 in new code and only fix the lines you touch.
- A refactor changes no behaviour: same HTTP status, body shape, error `code`, metric names, log fields, span names
  and config keys. If one of them has to change, say so and update every consumer (see "Contracts" below).
- No new dependencies, frameworks or modules without asking. Versions come from BOMs; pin only what the root
  `build.gradle` already pins.
- No speculative abstraction: no interface with one implementation unless it is a seam tests need (like
  `PaymentClient`), no generic base classes, no "utils" packages.

## Contracts that other files depend on

Changing one of these is a breaking change. Update its consumers in the same change, or don't change it:

| Contract                                                | Consumers                                                             |
|---------------------------------------------------------|-----------------------------------------------------------------------|
| Routes and response/request JSON                        | `services/api-gateway` routes, `http/*.http`, README API table, tests |
| ProblemDetail `code` values                             | clients, tests, `http/*.http`                                         |
| Meter names and attributes, Resilience4j instance names | `deploy/prometheus/alerts.yml`, `recording-rules.yml`, `deploy/grafana/dashboards/*.json` |
| `service.name` / Gradle project names                   | Prometheus `job` label in alerts, Loki `service_name`                 |
| JWT claims, `JWT_ISSUER`, `JWT_AUDIENCE`                | user-service issuer and every resource server                         |
| Env vars and `app.*` config keys                        | `application.yaml` defaults, `.env.example`, `docker-compose.yml`, README |
| Applied Flyway migrations                               | never edit one, add a new version                                     |

## Definition of done

1. `./gradlew build` passes (or at least `./gradlew :<module>:test` for a one-module change). Say so if you could
   not run it, and don't call the work done.
2. New behaviour has a test, and a bug fix has a test that failed before the fix.
3. Docs follow the code: the module `AGENTS.md` when an invariant or design decision changes, root `AGENTS.md` when a
   cross-cutting contract changes, README when an endpoint, env var or command changes, `http/*.http` when an
   endpoint changes.
4. No secrets, keys or tokens in code, config defaults, tests or logs.

## Asking vs deciding

Decide yourself on naming, file placement and test shape by following existing code. Ask before you break a contract
above, add a dependency, change security behaviour (auth, ownership, open paths), or delete data or migrations.
