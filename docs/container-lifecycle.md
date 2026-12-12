# Container lifecycle: shutdown, restarts and outages

How the services stop, restart and behave while a dependency is down. Settings are in each `application.yaml`,
`compose.app.yml` and `docker-compose.yml`.

> **Scope.** Measured on 2026-12-12 with one instance of each service in an isolated Compose project on one laptop
> (Docker Desktop, arm64). Single runs: the behaviour is what counts, the seconds are indicative.

## 1. Shutdown

| Time | What happens |
|---|---|
| 0 s | `docker compose stop` sends SIGTERM to `docker-init` (PID 1), which forwards it to the JVM. No shell is in between. |
| 0 s | The service stops taking connections. Running requests continue. |
| 0 s | At the same time, the OpenTelemetry agent makes its last export and stops (section 5). |
| up to 20 s | Running requests finish: `spring.lifecycle.timeout-per-shutdown-phase`. |
| + about 5 s | Only if requests are left: Tomcat gives up on them, then the connection pool closes. |
| 40 s | `stop_grace_period`: Docker sends SIGKILL. Never reached in the tests. |

How the timeouts fit together, shortest first. Keep this order when changing one:

```text
wait for a DB connection 5 s  <  gateway response timeout 10 s  <  shutdown phase 20 s  <  grace period 40 s
```

- **20 s** (was 30 s): callers get an answer or a 504 from the gateway within 10 s, so a longer drain only helps
  requests nobody waits for. With 30 s, a stuck request left 3 s before SIGKILL; now it's 13 s.
- **5 s for a connection** (Hikari's default is 30 s): see section 3.
- `ApplicationConfigurationTest` in each service checks these limits. It doesn't know Compose's 40 s.
- Compose stops dependents first: the gateway, then the services, then PostgreSQL and the Collector.
- Exit code 143 (128 + SIGTERM) is a clean stop; 137 is SIGKILL or an OOM kill.

**Observed.** To get requests of a known length, the `orders` table was locked from `psql`:

| Case | Stop took | Requests |
|---|---|---|
| Idle | 0.4–2.4 s | – |
| order-service with 5 requests of about 7 s | 6.6 s | 5 × 201, 5 rows written |
| api-gateway with the same 5 requests | 8.5 s | 5 × 201, 5 rows written |
| Whole stack, 5 requests through the gateway | 9.2 s | 5 × 201 |
| order-service, requests blocked for 70 s | 26.4 s | connection closed after 21 s, no rows |
| Idle, Collector stopped or frozen | 13–19 s | – |
| Blocked requests and a frozen Collector | 26.2 s | connection closed |

## 2. Restart policies

| Containers | Policy | Why |
|---|---|---|
| Services | `on-failure` | Retries crashes, `ExitOnOutOfMemoryError` and failed starts |
| PostgreSQL, Collector, Prometheus, Loki, Tempo, Grafana, Alertmanager | `on-failure` (new) | A crash or OOM kill would otherwise end the database or telemetry until someone noticed |
| `postgres-init`, `tempo-init` | none | One-shot jobs; `up` runs them again |

- `docker compose stop` is final. A SIGTERM that doesn't come from Docker (exit 143) counts as a failure and restarts.
- **No retry limit.** A service that can't start keeps trying with Docker's growing delay. A limit would leave it down
  after a long outage.
- **Unhealthy isn't a reason to restart.** Docker only reports it, and a restart wouldn't repair a database.
- **After Docker itself restarts, run `up -d` again.** The services may come back on their own, because they exit
  with 143, while the infrastructure exits with 0 and stays down. This was seen once and not tested systematically.
- `on-failure` isn't a scheduler. Replacing instances without downtime needs a second instance and an orchestrator.

| Case | Result |
|---|---|
| `docker compose restart order-service` under load | ready after 25 s. Its routes answered 500 through the gateway; the others were unaffected |
| `docker compose restart api-gateway` under load | ready after 16 s; every request failed meanwhile |
| SIGKILL to the order-service JVM | restarted by Docker, ready after 22 s |
| SIGKILL to PostgreSQL | running again at once, orders worked after 0.7 s |
| SIGKILL to the Collector | running again at once |
| order-service started without PostgreSQL | 4 restarts in 60 s; ready 13 s after the database was back |

## 3. PostgreSQL unavailable

40 s outages with six clients, stopped (`docker stop`) and frozen (`docker pause`):

| | Before (Hikari's 30 s) | Now (5 s) |
|---|---|---|
| Answer to callers | mostly 504 from the gateway after 10 s | mostly 500 from the service after 5 s |
| Work left behind | threads wait up to 20 s after the caller has gone | none |
| Ready again | 5 s after the database started | the same |

- Liveness stayed 200 and nothing restarted. Readiness fails, after up to 5 s, so a probe with a shorter timeout sees a
  timeout instead of the 503.
- The services reconnect by themselves. Afterwards all requests succeeded, apart from simulated payment declines.
- During a freeze, a few requests still ran into the gateway's 10 s: their query was already sent (section 5).
- `DatabaseConnectionTimeouts` still works as before; it counts timeouts, which now come sooner.

**Failures during a payment** (20 clients creating orders without a pause):

| Case | Responses 201 | New `PAID` orders | New `CREATED` orders |
|---|---|---|---|
| SIGKILL to the order-service JVM | 321 | 321 | 11 |
| PostgreSQL stopped for 6 s | 474 | 474 | 15, each with an ERROR in the log |

No confirmed order was lost and none was stored as `FAILED` after a successful payment. With the table locked, no
payment was attempted before the order could be stored.

## 4. Telemetry unavailable

Telemetry is never in the request path: the agent exports in the background from bounded queues. Neither health group
includes it, and the Collector only has to be started, not healthy, before the services.

| 40 s outage under load | Business requests |
|---|---|
| Collector stopped | about 2,670, all successful, latency unchanged |
| Collector frozen (connections hang) | about 2,710, one 502 from a simulated payment decline |
| Tempo, Loki and Prometheus stopped | about 2,670, two 502 from simulated payment declines |

- order-service also starts without a Collector, in the usual 20 s.
- What suffers is telemetry: data from the outage can be lost once the queues are full. Logs stay available on stdout.
- A 4-minute outage was tested earlier: `docs/instrumentation-strategy.md` §13.2.

## 5. Remaining limitations

None of these are fixed; they need a product or design decision.

1. **Interrupted orders aren't reconciled.** The order is committed before the payment, so a charge always has an order.
   If the process or the database fails before the outcome is stored, the order stays `CREATED`: charged or not, nobody
   knows. It can't be cancelled, and nothing resolves it yet. When only the database fails, an ERROR names the order
   ("was paid, but could not be marked PAID"). Find them with
   `SELECT id FROM orders WHERE status = 'CREATED' AND created_at < now() - interval '1 minute'`. A job that asks the
   payment provider by order id would close this (ADR-0007, *Proposed*).
2. **Order creation isn't idempotent.** A client that repeats a request after a broken connection can create a second
   order.
3. **Telemetry of the last requests is lost.** The agent stops at SIGTERM, together with Spring. Requests that finished
   while draining had no server span in Tempo and no log line in Loki. They are on stdout (`docker compose logs`).
4. **One instance means downtime.** Every restart is an outage of 10–25 s for that service.
5. **The gateway answers 500 when a service is down**, not 503, and has no retry or circuit breaker. Clients can't tell
   an outage from a bug (R12).
6. **A database outage is a 500**, not a 503 with `Retry-After`.
7. **Queries have no timeout.** A connection that hangs after the query was sent holds its thread until the database
   answers or TCP gives up. A driver `socketTimeout` would limit it, but also long Flyway migrations.
8. **Assistant calls can outlast both limits.** A model call may take 60 s and is retried; the gateway gives up after
   10 s (R3), and a shutdown after 20 s.
9. **user-service without `JWT_*_KEY` makes new keys at every start.** After a restart it rejects older tokens (401),
   while order- and product-service may accept them until they reload the keys.

Not tested: host or disk failure, network partitions between single containers, several instances, and
`ExitOnOutOfMemoryError` with a real memory leak.

## 6. Repeating the tests

Use a separate project (`-p lifecycle`), never one whose data matters, and stop other stacks first: the
infrastructure ports are fixed.

```bash
C="docker compose -p lifecycle -f docker-compose.yml -f compose.app.yml"   # in zsh, run these with bash
$C up -d --build --wait --wait-timeout 300

# Requests that take 8 s: lock the table, send orders to :8082 or :8080, then stop the service
$C exec -d postgres psql -U observability -d order_db \
  -c "BEGIN; LOCK TABLE order_schema.orders IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(8); COMMIT"
time $C stop order-service
$C logs order-service | grep -i 'graceful'
$C start order-service

# Outages: stop = gone, pause = hangs
$C stop postgres;        sleep 40; $C start postgres
$C pause otel-collector; sleep 40; $C unpause otel-collector

$C down -v
```
