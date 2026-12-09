---
paths:
  - "services/*/src/main/java/**/api/**"
  - "services/api-gateway/**"
  - "http/**"
---

# HTTP API conventions

- Paths: `/api/v1/<plural-noun>` with kebab-case segments, resource ids as `UUID` path variables. Breaking changes
  go to a new version prefix; they are never made in place.
- Verbs: `POST` create → `201` + `Location` (`ServletUriComponentsBuilder.fromCurrentRequest()`); `GET` → `200`;
  partial update with `PATCH` and a small request record. State changes are expressed as a target state
  (`{status: CANCELLED}`) and validated by the entity. Add `DELETE` only when the data is really deleted.
- Lists are paginated with `page` (≥0) and `size` (1..100, default 20) and a deterministic sort (a tiebreaker on
  `id`), and return `PageResponse<T>`. Never return an unbounded list.
- Request bodies are `record`s with Jakarta validation and a readable `message`. Controllers take `@Valid`.
- **Ownership**: the acting user comes from the token (`@AuthenticationPrincipal Jwt` → `CurrentUser.id(jwt)`),
  never from the body, query or path. Load per-user data with `findByIdAndCustomerId`-style queries and answer
  `404` (not `403`) for other users' resources, so existence doesn't leak.
- **Errors**: always RFC 9457 `ProblemDetail` through `ProblemDetails.of(status, CODE, detail)`. Codes are
  `UPPER_SNAKE_CASE`, prefixed with the resource (`ORDER_NOT_FOUND`, `ORDER_STATE_CONFLICT`), and stable once
  shipped. The `detail` must not leak internals (SQL, stack traces, upstream error bodies). Generic statuses
  (validation, 401/403, 500) already come from `libs/common`; don't redefine them.
- Status mapping used here: validation `400`, unauthenticated `401`, not found or not owned `404`, state conflict and
  optimistic lock `409`, upstream failure `502`, circuit open or dependency unavailable `503`.
- Security: every new endpoint is authenticated by default. Making one public needs an explicit
  `app.security.public-paths` entry and a reason in the PR.
- A new route needs a predicate in `services/api-gateway/src/main/resources/application.yaml`, a request in
  `http/<service>.http`, and a row in the README API table.
