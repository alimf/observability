---
paths:
  - "**/*.java"
---

# Java code conventions

## Package layout per service (`org.alim.<service>`)

user-service and order-service use the layer-first layout below. **product-service uses a package-by-feature DDD
layout** (`<feature>/{domain,application,api,infrastructure}`) defined in `services/product-service/AGENTS.md`,
which takes precedence there. New services follow product-service's layout unless an ADR says otherwise.

| Package                            | Contains                                                                                                     | May depend on                            |
|------------------------------------|--------------------------------------------------------------------------------------------------------------|------------------------------------------|
| `api`                              | `@RestController`s, request/response `record`s, the service's `@RestControllerAdvice`                        | `service`, `domain`, `org.alim.common`   |
| `service`                          | `@Service`s (transaction boundary), Spring Data repositories, outbound client interfaces and implementations | `domain`, `api` records, `observability` |
| `domain`                           | JPA entities, enums, domain exceptions                                                                       | nothing else in the service              |
| `observability`                    | `<Service>Metrics` (OTel meters)                                                                             | OTel API                                 |
| `config`                           | `@Configuration`, `@ConfigurationProperties` records                                                         | anything                                 |
| feature package (e.g. `assistant`) | a self-contained feature with its own config, exceptions and collaborators                                   | `service`, `domain`                      |

- `domain` never imports Spring Web, `api` or `service`.
- Business rules and state transitions live on the entity (`Order.cancel()` throws `OrderStateException`), not in
  controllers.
- Controllers are thin: get the acting user from `CurrentUser.id(jwt)`, call one service method, map to HTTP.
- No repositories, transactions or business logic in controllers.
- Services return response records (`OrderResponse.from(entity)`), never entities, to the web layer.

## Language and types

- `record` for DTOs, config properties and value objects. Prefer `switch` expressions.
- `var` only when the type is obvious from the right-hand side.
- `UUID` for ids, `Instant` for timestamps (UTC), `BigDecimal` for money (never `double`).
- Jackson 3: `tools.jackson.*` packages; annotations are still `com.fasterxml.jackson.annotation`.

## Injection and Lombok

- Constructor injection only: `@RequiredArgsConstructor` and `private final` fields. No field `@Autowired` in main
  code.
- On entities, only `@Getter` and `@NoArgsConstructor(access = PROTECTED)`. No `@Data`, `@Setter` or `@Builder`.
- Create entities with a static factory (`Order.create(..)`, `User.register(..)`).
- Change them through intent-named methods (`markPaid()`, `cancel()`).

## Logging

- `@Slf4j` with parameterized messages (`log.warn("Payment failure: {}", msg)`).
- Never log passwords, tokens, API keys, full request bodies or emails at INFO and above.
- Don't log and rethrow the same exception.
- Don't add request/trace ids by hand; MDC and the agent add them.

## Exceptions

- Unchecked, one class per domain error, in `domain` (or the feature package).
- The message must be safe to return to clients.
- Map to HTTP only in the service's `@Order(0)` advice, never with `@ResponseStatus` or try/catch in controllers.

## Comments and formatting

- Javadoc explains *why* or states the invariant (see `OrderController`, `ProblemDetails`). Don't restate the code.
- Comment non-obvious decisions; don't narrate code.
- 4-space indent, 8-space continuation, 120 columns.
- A blank line after a method signature that opens a multi-line body (as existing code does).
- Keep the import grouping of the file you are editing.

## Naming

- `XController`, `XService`, `XRepository`, `XMetrics`, `XExceptionHandler`, `XConfig`/`XConfiguration`,
  `XProperties`.
- Requests: `<Verb><Noun>Request` (`CreateOrderRequest`); responses: `<Noun>Response`.
- Exceptions: `<Noun><Problem>Exception` (`OrderNotFoundException`, `OrderStateException`).
- Tests: `<ClassUnderTest>Test`. Method names are behaviour sentences (`usersCannotReadOrUpdateEachOthersOrders`).
