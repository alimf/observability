---
paths:
  - "**/src/test/**"
---

# Testing conventions

- Tests run with `./gradlew test` and need nothing from Compose: H2 in PostgreSQL mode, no network, no agent. Never
  depend on a running service, the internet or the real Anthropic API.
- **Exception: PostgreSQL integration tests** (persistence adapters, migrations, constraints, locking) use
  Testcontainers. They extend the service's `PostgresIntegrationTest` base class and are skipped, not failed, when
  Docker is unavailable. Keep the fast suite meaningful without them: domain logic stays in plain unit tests.
- `src/test/resources/application.yaml` **replaces** the main one (same file name). A new main config key that
  the context needs at startup must be added there too.
- Choose the narrowest test that proves the behaviour:
    - Domain rules → plain JUnit unit test on the entity/service, no Spring context.
    - HTTP contract (status, `code`, JSON shape, auth, ownership) → `@SpringBootTest` + `@AutoConfigureMockMvc`
      (`spring-boot-starter-webmvc-test`), authenticated with `jwt().jwt(t -> t.subject(uuid).claim("roles", ..))`.
    - Gateway filters → plain unit tests with `MockServerWebExchange` (see `RequestIdFilterTest`).
- Every endpoint test suite covers: happy path, validation error (`VALIDATION_ERROR` + `errors[].field`), no token
  (`401 UNAUTHENTICATED`), and for per-user resources, another user getting `404`.
- Determinism: mock anything random or remote with `@MockitoBean` (`PaymentClient`, `OrderAssistant`/`ChatModel`).
  Use random UUIDs per test instead of relying on database cleanup or test order. No `Thread.sleep`.
- Assert the error `code`, not just the status, because the code is the contract.
- Test names are behaviour sentences (`ownerCanCancelOnceThenConflicts`). One behaviour per test. Explain
  non-obvious setup with a short comment (e.g. why a bean is mocked).
- Don't weaken or delete an existing assertion to make a change pass. If the behaviour is meant to change, say so.
