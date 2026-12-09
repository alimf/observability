# ADR-0008: Internal APIs and service-to-service authentication

- Status: Proposed
- Date: 2026-12-09
- Related: ADR-0004, ADR-0007, [`architecture-assessment.md`](../architecture-assessment.md) R5, D2, D3;
  [`service-boundaries.md`](../architecture/service-boundaries.md) §7, §8

## Context

Inventory's reservation endpoints and Catalogue's price quote are meant for order-service, not for customers. Today
all security is based on end-user JWTs issued by user-service, and the gateway routes by path prefix. If internal
endpoints were reachable with a customer token, any customer could reserve or release stock. Relaying the customer's
token would also make every service call look like a customer action.

## Decision

We will separate public and internal APIs, and authenticate services as themselves:

- **Public APIs** live under `/api/v1/...`, are routed by the gateway and authenticated with end-user tokens.
- **Internal APIs** live under `/internal/v1/...`. The gateway **doesn't route** `/internal/**` and explicitly denies
  it. Internal endpoints require the role `SERVICE`.
- **Service tokens:** user-service gains an OAuth 2.0 **client-credentials** endpoint (proposed:
  `POST /api/v1/auth/token`). It issues short-lived RS256 tokens with the same `iss` and `aud`, `sub` set to the
  client id (for example `order-service`), and `roles: ["SERVICE"]`. Client secrets come from environment variables
  and are stored hashed. Other services verify these tokens with the existing JWKS setup, with no change.
- `CurrentUser.id(jwt)` stays for customer endpoints only. Internal endpoints don't treat `sub` as a user id.
- Calling services cache the service token until shortly before it expires. They propagate `traceparent` (the OTel
  agent does this) and `X-Request-Id`.
- `ADMIN` endpoints (catalogue and stock management) use end-user tokens with role `ADMIN`. The first admin is
  created from configuration at startup (proposed), never through self-registration.

## Consequences

- Customers can't reach internal operations through the gateway, or directly with their own token.
- Every service keeps one verification path (the JWKS). Only the token claims differ.
- user-service grows a small authorization-server feature (client registry, client-credentials grant). If
  requirements grow (scopes, rotation, consent), replace it with Spring Authorization Server or an external
  identity provider in a superseding ADR.
- Local development needs client secrets for order-service in its environment, with defaults like the existing
  database passwords.

## Alternatives considered

- **Relay the customer's token:** no new infrastructure, but internal endpoints become callable by customers, and
  audit logs can't tell a system action from a user action.
- **Trust the internal network and only hide routes at the gateway:** no defence once anything inside the network is
  compromised. It contradicts the existing zero-trust choice (every service verifies tokens).
- **Mutual TLS between services:** strong, but it needs certificate infrastructure the local stack doesn't have. It
  could complement this later.
