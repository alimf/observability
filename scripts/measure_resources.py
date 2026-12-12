#!/usr/bin/env python3
"""Measures memory and CPU of the containerized services, idle and under a mixed workload.

Standard library only. Needs the stack of docker-compose.yml + compose.app.yml running and healthy:

  python3 scripts/measure_resources.py --clients 20 --duration 120            # Compose project "observability"
  python3 scripts/measure_resources.py --project sizing --base-url http://localhost:18080 --nmt

The workload goes through the gateway. It registers its own users (load-...@example.com) and creates orders, so run it
against a throwaway Compose project (`docker compose -p sizing ...`) if you want to keep your data clean. Every client is a
closed loop: one request at a time, then a pause (--think-ms; 0 = as fast as the service answers).

Reported per service:
  container   from the cgroup, read every second by a sidecar container (nothing runs inside the measured container):
              anon (heap, metaspace, code, stacks, buffers: what can't be reclaimed), total including page cache, peak, swap,
              CPU cores used, share of scheduler periods throttled, threads
  JVM         from jcmd, only with --nmt: native memory by category and live heap after a full GC. The services must run
              with -XX:NativeMemoryTracking=summary (e.g. ORDER_SERVICE_JVM_OPTIONS); the full GC runs after the load.

Results describe this workload on this machine. They are not a production capacity figure: see docs/resource-sizing.md.
"""
import argparse
import collections
import http.client
import json
import random
import re
import subprocess
import threading
import time
import urllib.parse
import uuid

SERVICES = ['user-service', 'order-service', 'product-service', 'api-gateway']
SIDECAR_IMAGE = 'postgres:16-alpine'  # already part of the stack; only its shell is used
JDK_IMAGE = 'eclipse-temurin:27-jdk'
PASSWORD = 'load-test-password'
MIB = 1024 * 1024

# Operation -> weight. Mostly reads; logins are few but CPU-heavy (bcrypt), orders hold a connection during payment.
MIX = {'list orders': 25, 'get order': 25, 'create order': 20, 'browse products': 20, 'profile': 7, 'log in': 3}


def run(*command, check=True):
    return subprocess.run(command, check=check, capture_output=True, text=True).stdout


class Client:
    """One simulated user with one keep-alive connection."""

    def __init__(self, base_url):
        self.url = urllib.parse.urlparse(base_url)
        self.connection = None
        self.email = f'load-{uuid.uuid4()}@example.com'
        self.token = None
        self.order = None

    def call(self, method, path, body=None):
        headers = {'Content-Type': 'application/json'}
        if self.token:
            headers['Authorization'] = 'Bearer ' + self.token
        try:
            if self.connection is None:
                self.connection = http.client.HTTPConnection(self.url.hostname, self.url.port, timeout=30)
            self.connection.request(method, path, json.dumps(body) if body else None, headers)
            response = self.connection.getresponse()
            text = response.read()
            return response.status, json.loads(text) if text else None
        except (OSError, http.client.HTTPException, ValueError) as error:
            if self.connection:
                self.connection.close()
            self.connection = None
            return type(error).__name__, None

    def log_in(self):
        status, body = self.call('POST', '/api/v1/auth/login', {'email': self.email, 'password': PASSWORD})
        if status == 200:
            self.token = body['access_token']
        return status

    def prepare(self):
        status, _ = self.call('POST', '/api/v1/users',
                              {'email': self.email, 'password': PASSWORD, 'displayName': 'Load test'})
        if status != 201 or self.log_in() != 200:
            raise SystemExit(f'Could not register and log in a load-test user (register: {status}).')

    def perform(self, operation):
        if operation == 'log in':
            return self.log_in()
        if operation == 'create order' or (operation == 'get order' and not self.order):
            status, body = self.call('POST', '/api/v1/orders', {'amount': round(random.uniform(1, 500), 2)})
            if status == 201:
                self.order = body['id']
            return status
        path = {'list orders': '/api/v1/orders', 'get order': f'/api/v1/orders/{self.order}',
                'browse products': '/api/v1/products', 'profile': '/api/v1/users/me'}[operation]
        return self.call('GET', path)[0]


class Sampler:
    """Reads the containers' cgroup files every second from a sidecar."""

    def __init__(self, containers):
        self.containers = containers
        self.samples = collections.defaultdict(list)
        ids = ' '.join(f'{service}={cid}' for service, cid in containers.items())
        script = f'''while :; do for p in {ids}; do d=$(echo /cg/docker/${{p#*=}}); [ -d $d ] || d=/cg/system.slice/docker-${{p#*=}}.scope
            echo "${{p%%=*}} $(cut -d' ' -f1 /proc/uptime) current $(cat $d/memory.current) peak $(cat $d/memory.peak) pids $(cat $d/pids.current) swap $(cat $d/memory.swap.current)" \
                 $(grep -E '^(anon|file|kernel|slab_reclaimable) ' $d/memory.stat) $(cat $d/cpu.stat) $(cat $d/memory.events)
          done; sleep 1; done'''
        self.name = f'resource-sampler-{uuid.uuid4().hex[:8]}'
        self.process = subprocess.Popen(
            ['docker', 'run', '--rm', '--name', self.name, '--cgroupns=host', '-v', '/sys/fs/cgroup:/cg:ro',
             '--entrypoint', 'sh', SIDECAR_IMAGE, '-c', script], stdout=subprocess.PIPE, text=True)
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.process.stdout:
            service, uptime, *pairs = line.split()
            sample = {key: int(value) for key, value in zip(pairs[::2], pairs[1::2])}
            sample['time'] = float(uptime)
            self.samples[service].append(sample)

    def mark(self):
        return {service: len(self.samples[service]) for service in self.containers}

    def summary(self, start, end):
        result = {}
        for service in self.containers:
            samples = self.samples[service][start[service]:end[service]]
            if len(samples) < 2:
                raise SystemExit(f'No cgroup samples for {service}; is this cgroup v2?')
            first, last = samples[0], samples[-1]
            periods = last.get('nr_periods', 0) - first.get('nr_periods', 0)
            result[service] = {
                'anon_avg_mib': sum(s['anon'] for s in samples) / len(samples) / MIB,
                'anon_max_mib': max(s['anon'] for s in samples) / MIB,
                'current_max_mib': max(s['current'] for s in samples) / MIB,
                'swap_max_mib': max(s['swap'] for s in samples) / MIB,
                'peak_since_start_mib': last['peak'] / MIB,
                'cpu_cores': (last['usage_usec'] - first['usage_usec']) / 1e6 / (last['time'] - first['time']),
                'throttled_periods': (last.get('nr_throttled', 0) - first.get('nr_throttled', 0)) / periods if periods else 0,
                'threads_max': max(s['pids'] for s in samples),
                'limit_hits': last['max'] - first['max'],
                'oom_kills': last['oom_kill'],
            }
        return result

    def stop(self):
        run('docker', 'rm', '-f', self.name, check=False)


def load(clients, duration, think_ms):
    """Runs the mix for `duration` seconds; returns [(operation, status, seconds)]."""
    results, lock = [], threading.Lock()
    deadline = time.monotonic() + duration

    def loop(client):
        mine = []
        while time.monotonic() < deadline:
            operation = random.choices(list(MIX), list(MIX.values()))[0]
            begin = time.monotonic()
            status = client.perform(operation)
            mine.append((operation, status, time.monotonic() - begin))
            if think_ms:
                time.sleep(random.uniform(0.5, 1.5) * think_ms / 1000)
        with lock:
            results.extend(mine)

    threads = [threading.Thread(target=loop, args=(client,)) for client in clients]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    return results


def native_memory(container):
    """Live heap after a full GC and committed native memory per category, in MiB (jcmd from a JDK sidecar)."""
    script = '''for p in /proc/[0-9]*; do [ "$(cat $p/comm 2>/dev/null)" = java ] && pid=${p#/proc/} && break; done
        jcmd $pid VM.native_memory summary; echo ===; jcmd $pid GC.run >/dev/null; jcmd $pid GC.heap_info'''
    output = run('docker', 'run', '--rm', '--user', '0', '--cap-add', 'SYS_PTRACE', '--pid', f'container:{container}',
                 '-e', 'JAVA_TOOL_OPTIONS=', '--entrypoint', 'sh', JDK_IMAGE, '-c', script)
    summary, _, heap = output.partition('===')
    if 'Total:' not in summary:
        return None
    result = {'total': int(re.search(r'Total:.*committed=(\d+)KB', summary).group(1)) // 1024}
    for category, committed in re.findall(r'-\s+(.+?) \(reserved=\d+KB, committed=(\d+)KB', summary):
        result[category.strip()] = round(int(committed) / 1024, 1)
    # G1 prints one heap line, the serial collector one per generation; the metaspace lines don't count.
    generations = re.findall(r'total (?:reserved \d+K, committed )?\d+K, used (\d+)K', heap)
    result['live heap after GC'] = round(sum(map(int, generations)) / 1024, 1)
    return result


def percentile(values, share):
    return sorted(values)[min(len(values) - 1, int(len(values) * share))] if values else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--project', default='observability', help='Compose project name')
    parser.add_argument('--base-url', default='http://localhost:8080', help='the gateway')
    parser.add_argument('--clients', type=int, default=20)
    parser.add_argument('--think-ms', type=float, default=100, help='average pause between requests of one client')
    parser.add_argument('--warmup', type=int, default=60, help='seconds of load before measuring (JIT, pools)')
    parser.add_argument('--duration', type=int, default=120, help='measured seconds')
    parser.add_argument('--idle', type=int, default=20, help='seconds measured without load, before the warm-up')
    parser.add_argument('--nmt', action='store_true', help='also read native memory tracking with jcmd')
    parser.add_argument('--json', help='write the raw summary to this file')
    args = parser.parse_args()

    containers = {}
    for service in SERVICES:
        containers[service] = run('docker', 'ps', '-q', '--no-trunc', '--filter', f'label=com.docker.compose.project={args.project}',
                                  '--filter', f'label=com.docker.compose.service={service}').strip()
        if not containers[service]:
            raise SystemExit(f'{service} is not running in Compose project {args.project}.')

    sampler = Sampler(containers)
    try:
        time.sleep(3)
        marks = [sampler.mark()]
        time.sleep(args.idle)
        marks.append(sampler.mark())
        clients = [Client(args.base_url) for _ in range(args.clients)]
        for client in clients:
            client.prepare()
        if args.warmup:
            load(clients, args.warmup, args.think_ms)
        marks.append(sampler.mark())
        results = load(clients, args.duration, args.think_ms)
        marks.append(sampler.mark())
        report = {'arguments': vars(args), 'idle': sampler.summary(marks[0], marks[1]),
                  'load': sampler.summary(marks[2], marks[3])}
    finally:
        sampler.stop()

    print(f'{args.clients} clients, {args.think_ms:g} ms pause, {args.duration} s after {args.warmup} s warm-up: '
          f'{len(results)} requests, {len(results) / args.duration:.0f}/s')
    report['requests_per_second'] = len(results) / args.duration
    print(f'\n{"operation":<16}{"count":>7}{"p50 ms":>8}{"p95 ms":>8}{"p99 ms":>8}  statuses')
    report['operations'] = {}
    for operation in MIX:
        times = [seconds * 1000 for name, _, seconds in results if name == operation]
        statuses = dict(collections.Counter(str(status) for name, status, _ in results if name == operation))
        p50, p95, p99 = (percentile(times, share) for share in (.5, .95, .99))
        report['operations'][operation] = {'count': len(times), 'p50': p50, 'p95': p95, 'p99': p99, 'statuses': statuses}
        print(f'{operation:<16}{len(times):>7}{p50:>8.0f}{p95:>8.0f}{p99:>8.0f}  {statuses}')

    for phase in ('idle', 'load'):
        print(f'\n{phase:<16}{"anon avg":>9}{"anon max":>9}{"total max":>10}{"peak":>6}{"swap":>6}{"CPU":>7}{"throttled":>10}'
              f'{"threads":>8}{"limit hits":>11}{"OOM":>4}   (MiB, cores)')
        for service, row in report[phase].items():
            print(f'{service:<16}{row["anon_avg_mib"]:>9.0f}{row["anon_max_mib"]:>9.0f}{row["current_max_mib"]:>10.0f}'
                  f'{row["peak_since_start_mib"]:>6.0f}{row["swap_max_mib"]:>6.0f}{row["cpu_cores"]:>7.3f}{row["throttled_periods"]:>10.1%}'
                  f'{row["threads_max"]:>8}{row["limit_hits"]:>11}{row["oom_kills"]:>4}')

    if args.nmt:
        report['nmt'] = {service: native_memory(container) for service, container in containers.items()}
        print('\nNative memory, committed MiB')
        for service, categories in report['nmt'].items():
            print(f'{service}: ' + (', '.join(f'{k} {v:g}' for k, v in categories.items() if v >= 1)
                                    if categories else 'not enabled (-XX:NativeMemoryTracking=summary)'))

    if args.json:
        with open(args.json, 'w') as file:
            json.dump(report, file, indent=2)


if __name__ == '__main__':
    main()
