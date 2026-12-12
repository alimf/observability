---
paths:
  - "**/src/test/**"
---

# Testing conventions

## Hard rules

- Never weaken or delete assertions to pass tests. Explicitly state intended behaviour changes.
- `./gradlew test` must pass offline: H2 (PostgreSQL mode), no Compose, running services, network, OTel agent or real Anthropic API.
- Assert error `code` alongside HTTP status; both are contracts.

## Test selection

Use the narrowest suitable test.

| Scope | Approach |
|---|---|
| Domain rules | Plain JUnit; no Spring context |
| HTTP contract (status, code, JSON, auth, ownership) | `@SpringBootTest` + `@AutoConfigureMockMvc` (`spring-boot-starter-webmvc-test`) |
| Gateway filters | Unit test with `MockServerWebExchange`; see `RequestIdFilterTest` |
| Persistence, migrations, constraints, locking | Testcontainers; extend `PostgresIntegrationTest` |

- Mock JWT authentication: `jwt().jwt(t -> t.subject(uuid).claim("roles", ..))`.
- `jwt()` alone doesn't map `roles` to `ROLE_*`. For role checks, add the real converter (see `ProductControllerTest`).
- PostgreSQL tests skip without Docker; keep domain tests independent.

## Endpoint coverage

| Scenario | Expected result |
|---|---|
| Happy path | Successful response |
| Invalid input | `VALIDATION_ERROR` + `errors[].field` |
| Missing token | `401 UNAUTHENTICATED` |
| Another user's resource | `404`, not `403` (prevent existence leaks) |

## Determinism

- Mock random/remote dependencies using `@MockitoBean`, not `@MockBean` (e.g. `PaymentClient`, `OrderAssistant`, `ChatModel`).
- Generate unique random UUIDs per test.
- Never depend on database cleanup or test execution order.
- No `Thread.sleep`.

## Style

- One behaviour per test; use behaviour-based names (e.g. `ownerCanCancelOnceThenConflicts`).
- Briefly explain non-obvious setup or mocking.

## Test configuration

`src/test/resources/application.yaml` replaces, not merges with, the main configuration. Mirror any new configuration required for test context startup.
