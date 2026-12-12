# Resource sizing: container limits, JVM memory, threads and connections

How the CPU and memory limits in `compose.app.yml` were chosen, and how to choose new ones.

> **Scope.** Everything here was measured on one laptop (2026-12-12; Apple M1 Pro, Docker Desktop VM with 10 CPUs and
> 7.7 GiB, arm64) with a synthetic load, short runs, and the load generator, database and telemetry backends on the same
> machine. It shows that the services *fit* their limits. It is **not** a production capacity figure: that needs a load
> test on the target hardware with real traffic patterns, data volumes and a soak of hours.

## 1. Settings

| Service | `cpus` | Memory limit (no swap) | Max heap (35%) | DB connections |
|---|---|---|---|---|
| user-service | 2.0 | 640 MiB | 224 MiB | 10 |
| order-service | 1.0 | 768 MiB | 270 MiB | 10 |
| product-service | 1.0 | 640 MiB | 224 MiB | 10 |
| api-gateway | 1.0 | 448 MiB | 158 MiB | – |

Override them in the shell or `.env` (`<SERVICE>` is `USER_SERVICE`, `ORDER_SERVICE`, `PRODUCT_SERVICE` or `API_GATEWAY`):

| Variable | Sets |
|---|---|
| `<SERVICE>_CPU_LIMIT` | `cpus` |
| `<SERVICE>_MEMORY_LIMIT` | `mem_limit` and `memswap_limit` |
| `<SERVICE>_JVM_OPTIONS` | `JDK_JAVA_OPTIONS`; replaces the default `-XX:+UseSerialGC` |
| `<SERVICE>_DB_POOL_SIZE` | HikariCP's maximum pool size (not for the gateway) |

Where the JVM flags live:

- **Image** (`JAVA_TOOL_OPTIONS`, `Dockerfile`): `-XX:MaxRAMPercentage=35 -XX:+ExitOnOutOfMemoryError`, plus
  `MALLOC_ARENA_MAX=2`.
- **Compose** (`JDK_JAVA_OPTIONS`): the collector, because it depends on the limits set there. The `java` launcher applies
  it after `JAVA_TOOL_OPTIONS`, so a flag there wins, e.g. `ORDER_SERVICE_JVM_OPTIONS="-XX:+UseG1GC -XX:MaxRAMPercentage=50"`.
- Host runs (`bootRun`) use neither and are unchanged.

## 2. What the JVM detects

Java is Temurin 27.0.1.1 (JRE). Container support is on by default and reads cgroup v2. Checked in the running services
with `jcmd <pid> VM.info` and in Prometheus (`jvm_cpu_count`):

| | user | order | product | gateway |
|---|---|---|---|---|
| `active_processor_count` | 2 | 1 | 1 | 1 |
| Memory and swap limit | 640 MiB | 768 MiB | 640 MiB | 448 MiB |

Worth knowing:

- **Fractions round up.** `cpus: 0.5` is 1 processor and `1.5` is 2, for GC threads, JIT threads, Netty event loops and
  the common pool. The quota still throttles at the real limit.
- **JDK 27 picks G1 everywhere**, also with 1 CPU and 384 MiB. Older JDKs chose the serial collector there.
- **Without a memory limit** the JVM sizes itself from the whole Docker VM. Always set one, also for `docker run`.
- **Thread stacks reserve 2 MiB** on arm64, but only touched pages count: about 17 MiB for order-service at 140 threads.
- **Docker adds swap silently.** `mem_limit` alone allows the same amount again as swap, hence `memswap_limit`.

Check any combination without starting a service:

```bash
docker run --rm --memory 640m --cpus 1 --entrypoint java observability/user-service:local -XshowSettings:system -version
docker run --rm --memory 640m --cpus 1 --entrypoint java observability/user-service:local -XX:+PrintFlagsFinal -version \
  | grep -E 'MaxHeapSize|UseG1GC|ParallelGCThreads'
```

## 3. Workload

`scripts/measure_resources.py`, through the gateway: 25% list orders, 25% get order, 20% create order (simulated payment,
20–150 ms), 20% browse products (500 seeded), 7% profile, 3% log in (bcrypt).

- **Normal:** 20 clients, 100 ms average pause, about 150 requests/s.
- **Saturating:** 100 clients without a pause.

Memory is the cgroup's `anon` (heap, metaspace, code, stacks, native buffers: what the kernel can't reclaim). Native
memory tracking was on, which costs about 10 MiB per service.

## 4. Baseline: why the old settings had to change

Before: 75% heap, limits of 512/768/512/384 MiB, no CPU limit, Docker's default swap. Normal load:

| | user | order | product | gateway |
|---|---|---|---|---|
| Limit, MiB | 512 | 768 | 512 | 384 |
| Peak, MiB | 512 | 768 | 512 | 384 |
| **Swapped out, MiB** | **154** | **103** | **166** | **129** |
| Heap committed, MiB | 195 | 270 | 193 | 152 |
| Heap live after a full GC, MiB | 55 | 68 | 57 | 39 |
| CPU, cores | 0.46 | 0.24 | 0.14 | 0.16 |

Every service needed more than its limit, and swap hid it. With swap off and otherwise the same settings, user-service
and product-service were OOM-killed during startup (exit 137) and the stack never became healthy.

The arithmetic shows why: 75% of 512 MiB is a 384 MiB heap, next to about 300 MiB that isn't heap.

## 5. Where the memory goes

Native memory tracking after the normal load with the final settings, committed MiB:

| | user | order | product | gateway |
|---|---|---|---|---|
| Heap | 111 | 177 | 114 | 94 |
| Metaspace and classes | 126 | 151 | 131 | 81 |
| JIT code | 63 | 84 | 67 | 53 |
| Thread stacks | 5 | 7 | 5 | 4 |
| Symbols, shared classes, internal, NMT | 54 | 62 | 56 | 41 |
| Direct buffers ("Other") | < 1 | < 1 | < 1 | 2 |
| **Outside the heap, from the cgroup** (`anon` − heap) | **285** | **320** | **297** | **208** |

The cgroup figure is higher than NMT's sum because it includes what glibc's allocator holds on to.

What each choice saves, `anon` in MiB under the normal load (1 GiB limit, 256 MiB max heap, 1 CPU, 60 s):

| | user | order | product | gateway |
|---|---|---|---|---|
| G1 (JDK 27's default) | 584 | 685 | 600 | 448 |
| Serial collector | 468 | 576 | 504 | 358 |
| Serial, `MALLOC_ARENA_MAX=2` | 394 | 496 | 420 | 303 |
| The same without the OTel agent | 296 | 388 | 318 | 199 |

- **Observability costs about 100 MiB per service** (classes, code, symbols and buffers of the agent), and startup takes
  roughly twice as long at 1 CPU (e.g. 18.6 s instead of 9.4 s for user-service).
- **Serial instead of G1:** 90–116 MiB less. Latency was no worse in these runs. With 2+ CPUs and a heap of 1 GiB or
  more, measure G1 again: its shorter pauses start to matter there.
- **Two malloc arenas:** 55–85 MiB less, no measurable slowdown here.

## 6. Why these values

**Heap: 35% of the limit.** The memory outside the heap hardly depends on the limit, so the percentage follows from it:

```text
limit ≥ max heap + outside the heap + about 15–20% margin
user-service: 224 + 285 = 509 of 640 MiB (80%)
```

- A percentage, not `-Xmx`, so that raising the limit also raises the heap.
- A 35% heap is still more than 3 times the live set (36–76 MiB).
- **Larger limits should get a larger percentage**, because the rest doesn't grow with them. For 2 GiB, 60–65% is a
  starting point to verify.
- Metaspace, code cache (240 MiB reserved) and direct memory (at most the max heap) have no caps of their own. The
  margin covers their growth. A cap would turn growth into an error, so set one only after seeing a leak.

Worst case, checked: the whole heap committed up front (`-XX:InitialRAMPercentage=35 -XX:+AlwaysPreTouch`) plus the
saturating load (measured with 1 CPU for user-service and 10 order connections). No limit hits, swap or kills:

| | user | order | product | gateway |
|---|---|---|---|---|
| Peak, MiB | 540 | 645 | 554 | 398 |
| Share of the limit | 84% | 84% | 87% | 89% |

**CPU.** Limits are caps, not reservations.

- user-service gets 2, because bcrypt makes logins CPU bursts. With 1 CPU, 18% of scheduler periods were throttled under
  the normal load and login p95 was 225 ms; with 2, 1% and 102 ms (97 ms without a limit).
- The others used 0.13–0.24 cores under the normal load, with under 2% throttled.
- Startup is the CPU-heaviest phase: 10–24 s with these limits, inside the healthcheck's 90 s start period.

**Connection pools.** Normal load used at most 4 of 10 connections.

- **order-service: 10.** It was 20 for a while, because an order held its connection while waiting for the payment. Since
  it no longer does, more connections don't help. Under saturation, two alternating runs each:

  | Pool | Requests/s | List orders p50 | order-service CPU |
  |---|---|---|---|
  | 10 | 375, 380 | 281, 222 ms | 1.00 (its limit) |
  | 20 | 343, 381 | 201, 198 ms | 1.00 (its limit) |

  CPU is the limit in all four. In the slowest run the simulated payment declines had opened the circuit breaker for a
  while. Absolute numbers aren't comparable with the other tables: they come from a different session.
- **user-service and product-service: 10.** Saturated user-service had 76 callers waiting for a connection, but its CPU
  was at 100%: more connections would only move the queue.
- **PostgreSQL** allows 100 connections, 3 reserved. One instance of each service uses up to 30, so three instances of
  each still fit, with little to spare.

**Request threads: unchanged.** Tomcat's default maximum is 200. Saturation reached about 140 threads in the process
without trouble, and the memory check above includes them. Each client waits for its answer, so more than 100
concurrent requests weren't tested. Set `SERVER_TOMCAT_THREADS_MAX` if a lower cap is needed.

**Other consumers.** Netty (gateway) runs one event loop per processor with a minimum of 4. The agent's export queues
are bounded; memory stayed flat during a 4-minute Collector outage (`docs/instrumentation-strategy.md` §13.2, with the
old limits).

## 7. Final settings under load

| Normal load (151 requests/s) | user | order | product | gateway |
|---|---|---|---|---|
| `anon` average, MiB | 396 | 497 | 411 | 302 |
| Peak incl. page cache, MiB | 478 | 529 | 473 | 375 |
| Share of the limit | 75% | 69% | 74% | 84% |
| CPU, cores | 0.46 | 0.23 | 0.13 | 0.13 |
| Swap, OOM kills, restarts | 0 | 0 | 0 | 0 |

Measured before the order flow changed (section 6, connection pools). In the saturating runs after it, order-service
peaked at 542 MiB.

## 8. Resizing

1. Start a throwaway stack with the new limits. Stop yours first: the infrastructure ports are fixed.

   ```bash
   export USER_SERVICE_JVM_OPTIONS="-XX:+UseSerialGC -XX:NativeMemoryTracking=summary"   # same for the other services
   docker compose -p sizing -f docker-compose.yml -f compose.app.yml up -d --build --wait --wait-timeout 300
   ```

2. Measure: `python3 scripts/measure_resources.py --project sizing --nmt` (`--help` lists the options). Use a warm-up of at
   least 60 s: with 20 s, JIT compilation dominated the CPU and led to a wrong conclusion about the pool size.
3. Read the result:
   - *limit hits*, *swap* or *OOM* above 0: raise the limit or lower the percentage.
   - Live heap above about half of the max heap: raise the percentage or the limit.
   - *throttled* above a few percent under normal load: raise the CPU limit.
4. Remove the stack: `docker compose -p sizing -f docker-compose.yml -f compose.app.yml down -v`.

## 9. Not covered

- The order assistant (`/chat`): no model calls were made, so its heap and buffers are unmeasured.
- Long runs: leaks and slow growth wouldn't show in minutes.
- amd64, Kubernetes, more than one instance, and large tables.
- An alert on container memory. Prometheus has the JVM's view (`jvm_memory_*`) but no cgroup metrics; that needs cAdvisor
  (PLAN.md).
