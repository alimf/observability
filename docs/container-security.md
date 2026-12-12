# Container security

What is restricted in the containers, what was checked before restricting it, how secrets get in, and the exceptions.
Files: `Dockerfile`, `compose.app.yml` (services), `docker-compose.yml` (third-party infrastructure).

> **Scope.** A local development stack on loopback ports. This hardens the containers; it doesn't make the stack ready for
> an untrusted network (section 6).

## 1. Controls

| Control | user, order, product | api-gateway | Infrastructure |
|---|---|---|---|
| User | 10001, no login shell | 10001, no login shell | the image's own non-root user; exceptions in section 5 |
| Root filesystem | read-only | read-only | writable (section 5) |
| `/tmp` | tmpfs 64 MiB, `nosuid`, `nodev`, `noexec` | the same, but `exec` (section 5) | – |
| Capabilities | none | none | none; exceptions in section 5 |
| `no-new-privileges` | yes | yes | yes |
| Process and thread limit | 512 | 512 | – |
| Privileged, host namespaces, Docker socket | no | no | no |
| Published ports | `127.0.0.1` only | `127.0.0.1` only | `127.0.0.1` only |

- The application files belong to root, so the process couldn't change its own code even on a writable filesystem.
- Docker's default seccomp profile stays on.
- CPU and memory limits: `docs/resource-sizing.md`.

## 2. What the containers need

Observed on 2026-12-12 (Docker Desktop, arm64) by running the services with a writable root filesystem and comparing it
with the image (`docker diff`):

- **Writes:** only `/tmp` (Tomcat's work directories, the JVM's `hsperfdata`), under 0.2 MiB. Logs go to stdout and OTLP.
  The 64 MiB leave room for multipart uploads, which no endpoint accepts today. tmpfs counts towards the memory limit.
- **Capabilities:** none in use, and all ports are above 1024. Docker still left 14 in the bounding set before `cap_drop`.
- **Threads:** 145 processes and threads at most, under a saturating load.

## 3. Actuator

Only `health` and `info` exist. Everything else (`env`, `configprops`, `loggers`, `heapdump`, ...) is off in three layers:

1. **Exposure:** `management.endpoints.web.exposure.include` lists `health` and `info`.
2. **Access:** `management.endpoints.access.default: none`. Before this, one stray
   `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=*` published `env` and `configprops` without a login (checked).
3. **Authorization** (`libs/common`): any other `/actuator/**` path needs `ROLE_ADMIN`. The gateway has no authentication,
   so there the first two layers count.

Health details (database, circuit breakers, disk) are for `ROLE_ADMIN`; any registered user could read them before.
Anonymous callers get the status only. `ActuatorExposureTest` in each service covers this with every endpoint exposed.

To look at an endpoint for a while, set both variables on that one service and remove them afterwards. A servlet service
also needs an admin token; on the gateway the endpoint is open to everyone who reaches the port:

```bash
MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics MANAGEMENT_ENDPOINT_METRICS_ACCESS=read-only \
  ./gradlew :services:order-service:bootRun
```

## 4. Secrets

| Secret | Needed by | If missing |
|---|---|---|
| `USER_DB_PASSWORD`, `ORDER_DB_PASSWORD`, `PRODUCT_DB_PASSWORD` | the service and `postgres-init` | local default (the role name) |
| `POSTGRES_ADMIN_PASSWORD` | `postgres`, `postgres-init` | local default |
| `JWT_PRIVATE_KEY`, `JWT_PUBLIC_KEY` (PEM) | user-service | temporary keys; every restart invalidates all tokens |
| `ANTHROPIC_API_KEY` | order-service | `/chat` answers 503 |
| `GRAFANA_ADMIN_PASSWORD` | Grafana | local default `admin` |

**Rules**

- Inject secrets when the container starts. Never use `ARG`, `ENV` or `COPY` for them: build arguments and layers stay
  readable in the image (`docker history`).
- The build takes only `SERVICE`, `ARTIFACTS`, image names and version labels. If it ever needs a credential (e.g. a private
  Maven repository), use a BuildKit secret mount (`RUN --mount=type=secret`).
- `.dockerignore` is an allow-list that also excludes key and secret files. `.gitignore` covers `.env*`, `secrets/` and key
  files.
- **Anything but local development must set every secret in the table.** The defaults are public, and nothing stops a
  service from starting with them.

**Locally:** export them in the shell or put them in the git-ignored `.env`.

**Beyond that:** prefer files over environment variables, which `docker inspect` shows to anyone with Docker access. Spring
reads a directory of files without a code change; each file is named after the variable:

```yaml
services:
  user-service:
    environment:
      SPRING_CONFIG_IMPORT: "configtree:/run/secrets/"
    secrets: [ DB_PASSWORD ]   # DB_PASSWORD wins over USER_DB_PASSWORD
secrets:
  DB_PASSWORD:
    file: ./secrets/user-db-password
```

- The file must be readable by UID 10001. Compose mounts it with the host file's permissions.
- An environment variable of the same name wins over the file, so leave it unset.

**Checked:** Git history and the four images (`docker history`, image environment) were searched for API keys, tokens and
private keys; none found. This was a pattern search, not a dedicated scanner.

## 5. Exceptions

| Exception | Reason |
|---|---|
| api-gateway: `/tmp` with `exec` | Netty unpacks its native epoll library there and loads it. The image contains that library for x86_64 only. With `noexec`, an amd64 gateway would silently fall back to the slower NIO transport; arm64 uses NIO either way. amd64 itself wasn't run. |
| postgres: starts as root with `DAC_OVERRIDE`, `SETGID`, `SETUID` | The official entrypoint looks through the data directory and then switches to the `postgres` user. Removing any of the three stops it from starting. The server itself runs as UID 70 without capabilities. |
| tempo-init: root with `CHOWN` | A one-shot job that gives a new volume to Tempo's user. No network. |
| Infrastructure: writable root filesystem | Grafana keeps its database in the container and Tempo writes to `/var/tempo`. Their writes can change with any image update, so read-only would need checking on every upgrade. |
| `postgres-init`: passwords as `psql` arguments | Visible in `docker inspect`, like the environment of any container. Acceptable locally. |
| Committed default passwords | Local-only values, so that the stack starts without setup. Ports are loopback-only. |
| Grafana: anonymous viewer, `admin`/`admin` | Local convenience. |

A bind mount instead of the `postgres-data` volume would also need `CHOWN` and `FOWNER`.

## 6. Not covered

- TLS and authentication between containers (ADR-0008). Prometheus, Loki, Tempo and Alertmanager have no login.
- A separate management port; Actuator shares the application port.
- Image vulnerability scanning and signing, and digest pins for the third-party images (tags only today).
- User-namespace remapping or rootless Docker: a host setting.

## 7. Verification

After changing a restriction, an image or the JDK, start a separate, fresh stack and send traffic through the gateway:

```bash
docker compose -p harden -f docker-compose.yml -f compose.app.yml up -d --build --wait --wait-timeout 300
python3 scripts/measure_resources.py --project harden --clients 5 --warmup 10 --duration 30   # statuses per operation
docker compose -p harden -f docker-compose.yml -f compose.app.yml logs | grep -iE 'permission denied|read-only file'
docker compose -p harden -f docker-compose.yml -f compose.app.yml down -v
```

Done on 2026-12-12 with existing and with fresh volumes:

- Every container started, the API calls through the gateway succeeded (including database writes), and no log showed a
  permission error.
- Metrics of all four services reached Prometheus, logs Loki and traces Tempo; ECS logs appeared on stdout.
- 100 clients without a pause: no restarts or OOM kills. One of 11,430 requests failed, with a 502 on order creation.
- PostgreSQL restarted on its existing volume.
