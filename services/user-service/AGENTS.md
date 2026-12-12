# user-service (:8081)

Identity provider for the system: registration, login, token issuing, and the public key set. Package root
`org.alim.user`; database `user_db` / schema `user_schema`.

## API

- `POST /api/v1/users` (register), `POST /api/v1/auth/login`, `GET /api/v1/users/me`, `GET /.well-known/jwks.json`.
- Public paths (no token) are listed in `app.security.public-paths`: register, login and JWKS only. Any other
  endpoint must be authenticated.
- Login returns an OAuth-style body: `access_token`, `token_type`, `expires_in`. Keep those snake_case field names.

## Security invariants (don't weaken these)

- Passwords: bcrypt through the delegating `PasswordEncoder` (`{bcrypt}` prefix). Never store, log or return a
  password or hash.
- Login doesn't reveal which accounts exist: unknown emails run a dummy bcrypt check (constant-ish timing) and both
  cases return the same `INVALID_CREDENTIALS` 401. Don't add a "user not found" branch to login.
- Emails are normalized (`UserService.normalizeEmail`: trim + lower-case, `Locale.ROOT`) before every lookup and
  save. Uniqueness is enforced by a DB constraint, and `saveAndFlush` turns a concurrent duplicate into
  `EMAIL_ALREADY_REGISTERED`.
- Roles go into the `roles` claim, and `libs/common` maps them to `ROLE_*` authorities. Users can't choose
  their own role at registration.

## Tokens (`config.JwtConfig`, `service.JwtTokenService`)

- RS256. `JwtConfig` loads `app.jwt.private-key/public-key` PEMs or generates an **ephemeral** pair (dev only:
  tokens become invalid on restart and across instances). It also defines the `JwtDecoder` for its own `/me`.
- `sub` is the user UUID; `iss`/`aud` come from `JWT_ISSUER`/`JWT_AUDIENCE`, which must match every resource
  server's config. Changing claims, issuer, audience or the key id breaks every resource server
  (order-service, product-service), so update them in the same change.
- Key rotation means publishing the new key in JWKS before signing with it. Never remove a key that still-valid
  tokens were signed with.

## Metrics (`observability.UserMetrics`)

- `users.registered` and `users.logins{outcome}` (`outcome`: `success` or `failure`).
- The `HighLoginFailureRate` alert uses `users_logins_total`, so grep `deploy/` before changing them.

## Tests

- `AuthFlowTest`: register → login → `/me` end to end with a real signed token. Extend it for any auth change.
- `ApplicationConfigurationTest`: host defaults and environment overrides in the main `application.yaml`.
- `HealthProbesTest`: the probe groups; a database outage makes readiness fail while liveness stays up.
