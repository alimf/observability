---
paths:
  - "services/*/src/main/java/**/api/**"
  - "services/api-gateway/**"
  - "http/**"
---

# HTTP API conventions

## Paths & versioning

- `/api/v1/<plural-noun>`, kebab-case segments, resource ids as `UUID` path variables.
- Breaking changes get a new version prefix. Never change a published version in place.

## Verbs

| Action | Verb | Response |
|---|---|---|
| Create | `POST` | `201` + `Location` (see below) |
| Read | `GET` | `200` |
| Partial update | `PATCH` | Small request record |
| Delete | `DELETE` | Only when data is really deleted |

- `Location`: `ServletUriComponentsBuilder.fromCurrentRequest().path("/{id}").buildAndExpand(id)`.
- State changes send the target state (`{"status": "CANCELLED"}`); the entity validates the transition.

## Lists

- Always paginated. Never return an unbounded list.
- `page` ≥ 0; `size` 1..100, default 20.
- Deterministic sort, with `id` as the tiebreaker.
- Return `PageResponse<T>`.

## Request bodies

- Records with Jakarta validation and readable messages.
- Controllers take `@Valid`.

## Ownership

- Acting user comes only from the token: `@AuthenticationPrincipal Jwt` → `CurrentUser.id(jwt)`.
  Never from the body, query or path.
- Load per-user data with `findByIdAndCustomerId`-style queries.
- Another user's resource → `404`, not `403`, so existence doesn't leak.

## Errors

- Always RFC 9457 `ProblemDetail` via `ProblemDetails.of(status, CODE, detail)`.
- Codes: `UPPER_SNAKE_CASE`, resource-prefixed (`ORDER_NOT_FOUND`, `ORDER_STATE_CONFLICT`),
  stable once shipped.
- `detail` never leaks internals: SQL, stack traces, upstream error bodies.
- Validation, 401/403 and 500 already come from `libs/common`. Don't redefine them.

| Situation | Status |
|---|---|
| Validation failure | `400` |
| Unauthenticated | `401` |
| Authenticated, but the role is missing | `403` |
| Not found, or not owned | `404` |
| State conflict, optimistic lock | `409` |
| Well-formed, but a domain rule rejects a value (product-service) | `422` |
| Upstream failure | `502` |
| Circuit open, dependency unavailable | `503` |

## Security

- Every new endpoint is authenticated by default.
- Making one public needs an `app.security.public-paths` entry and a reason in the PR.

## New route checklist

- [ ] Predicate in `services/api-gateway/src/main/resources/application.yaml`
- [ ] Request in `http/<service>.http`
- [ ] Row in the README API table
