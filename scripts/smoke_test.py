#!/usr/bin/env python3
"""Smoke test of the running stack: the main API calls through the gateway, then their telemetry.

    make stack-smoke                        # the services in containers
    python3 scripts/smoke_test.py           # the services on the host (bootRun)

All requests share one trace id, so the test finds exactly its own traces in Tempo and logs in Loki. Every run registers a
new user (smoke-...@example.com) and creates one to five orders, which stay in the databases.

Standard library only, Python 3.9+. Exit codes: 0 passed, 1 a check failed.
"""
import argparse
import http.client
import json
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

SERVICES = {'api-gateway', 'user-service', 'order-service', 'product-service'}
PASSWORD = 'correct-horse-battery'
ORDER_ATTEMPTS = 5
TRACE_ID = secrets.token_hex(16)


class CheckError(Exception):
    """A check failed."""


def call(method, url, body=None, token=None):
    """Returns status and parsed JSON body; an HTTP error status is a result, not an exception."""
    headers = {'Content-Type': 'application/json', 'traceparent': f'00-{TRACE_ID}-{secrets.token_hex(8)}-01'}
    if token:
        headers['Authorization'] = f'Bearer {token}'
    data = None if body is None else json.dumps(body).encode()
    try:
        with urllib.request.urlopen(urllib.request.Request(url, data, headers, method=method), timeout=15) as response:
            status, content = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, content = error.code, error.read()
    except (OSError, http.client.HTTPException) as error:
        raise CheckError(f'{method} {url}: {error}') from error
    try:
        return status, json.loads(content) if content else None
    except ValueError:
        return status, None


def expect(name, expected, result):
    status, body = result
    if status != expected:
        raise CheckError(f'{name}: expected {expected}, got {status} {json.dumps(body)}')
    print(f'ok    {name} ({status})')
    return body


def check_api(gateway):
    api = f'{gateway}/api/v1'
    user = {'email': f'smoke-{TRACE_ID[:12]}@example.com', 'password': PASSWORD}
    expect('gateway is ready', 200, call('GET', f'{gateway}/actuator/health/readiness'))
    expect('register', 201, call('POST', f'{api}/users', {**user, 'displayName': 'Smoke test'}))
    token = expect('log in', 200, call('POST', f'{api}/auth/login', user))['access_token']
    expect('own profile', 200, call('GET', f'{api}/users/me', token=token))
    expect('orders need a token', 401, call('GET', f'{api}/orders'))

    # Simulated payments fail at random (PAYMENT_FAILURE_RATE), so a declined one is no defect of the stack.
    for attempt in range(1, ORDER_ATTEMPTS + 1):
        result = call('POST', f'{api}/orders', {'amount': 42.00}, token)
        if result[0] != 502 or attempt == ORDER_ATTEMPTS:
            break
        print('      payment declined, trying again')
    order = expect('create an order', 201, result)
    expect('read the order', 200, call('GET', f'{api}/orders/{order["id"]}', token=token))
    expect('browse products', 200, call('GET', f'{api}/products'))


def services_in_tempo(tempo):
    _, trace = call('GET', f'{tempo}/api/traces/{TRACE_ID}')
    return {attribute['value'].get('stringValue')
            for batch in (trace or {}).get('batches', [])
            for attribute in batch['resource']['attributes'] if attribute['key'] == 'service.name'}


def services_in_prometheus(prometheus):
    query = urllib.parse.urlencode({'query': 'count by (job) (target_info)'})
    _, body = call('GET', f'{prometheus}/api/v1/query?{query}')
    return {series['metric'].get('job') for series in ((body or {}).get('data') or {}).get('result', [])}


def services_in_loki(loki):
    query = urllib.parse.urlencode({'query': f'{{service_name=~".+"}} | trace_id="{TRACE_ID}"', 'limit': 1000})
    _, body = call('GET', f'{loki}/loki/api/v1/query_range?{query}')
    return {stream['stream'].get('service_name') for stream in ((body or {}).get('data') or {}).get('result', [])}


def check_telemetry(name, find, url, services, deadline):
    """Telemetry arrives in batches, so this asks until every service shows up or the time is over."""
    while True:
        try:
            missing, problem = services - find(url), ''
        except CheckError as error:
            missing, problem = services, f' ({error})'
        if not missing:
            print(f'ok    {name} of {", ".join(sorted(services))}')
            return
        if time.monotonic() > deadline:
            raise CheckError(f'{name}: nothing from {", ".join(sorted(missing))}{problem}')
        time.sleep(2)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--gateway', default='http://localhost:8080')
    parser.add_argument('--tempo', default='http://localhost:3200')
    parser.add_argument('--prometheus', default='http://localhost:9090')
    parser.add_argument('--loki', default='http://localhost:3100')
    parser.add_argument('--telemetry-timeout', type=float, default=90, metavar='SECONDS', help='default: %(default)s')
    options = parser.parse_args()

    print(f'trace {TRACE_ID} through {options.gateway}')
    check_api(options.gateway.rstrip('/'))
    deadline = time.monotonic() + options.telemetry_timeout
    check_telemetry('traces', services_in_tempo, options.tempo, SERVICES, deadline)
    check_telemetry('metrics', services_in_prometheus, options.prometheus, SERVICES, deadline)
    # The gateway writes no log line per request.
    check_telemetry('logs', services_in_loki, options.loki, SERVICES - {'api-gateway'}, deadline)
    print('\nPASSED')


if __name__ == '__main__':
    try:
        main()
    except CheckError as error:
        print(f'\nFAILED: {error}', file=sys.stderr)
        sys.exit(1)
