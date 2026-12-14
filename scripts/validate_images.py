#!/usr/bin/env python3
"""Checks the Dockerfile with Hadolint and the service images with Trivy (docs/image-validation.md).

    python3 scripts/validate_images.py lint                  # the Dockerfile
    python3 scripts/validate_images.py scan                  # the four images observability/<service>:local
    python3 scripts/validate_images.py scan user-service --image registry.example.com/user-service@sha256:...
    python3 scripts/validate_images.py inspect               # size, layers and contents; never fails
    python3 scripts/validate_images.py all                   # lint and scan: the gate for CI

Needs Docker and Python 3.9+, nothing else. Exit codes: 0 passed, 1 findings, 2 the check itself didn't work.
Full reports: build/image-validation/<service>.json.
"""
import argparse
import collections
import datetime
import json
import pathlib
import subprocess
import sys

# Pinned by version and index digest. Trivy's releases were compromised in March 2026 (GHSA-69fq-xp46-6x23): before
# changing its pin, verify the signature as described in docs/image-validation.md section 2.
HADOLINT = 'hadolint/hadolint:v2.16.1@sha256:e34c5043282e5d76212d5aff8e0cf002fb9348d6ccf19bd487b4a4675a16ff6d'
TRIVY = 'aquasec/trivy:0.76.2@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb'

SERVICES = ['user-service', 'order-service', 'product-service', 'api-gateway']
BLOCKING = ('CRITICAL', 'HIGH')
CACHE_VOLUME = 'observability-trivy-cache'
ROOT = pathlib.Path(__file__).resolve().parent.parent
REPORTS = ROOT / 'build' / 'image-validation'


class CheckError(Exception):
    """The check couldn't run, so it says nothing about the image."""


def run(command, **options):
    result = subprocess.run(command, capture_output=True, text=True, **options)
    if result.returncode != 0:
        raise CheckError(f'{" ".join(command[:3])} ... failed:\n{result.stderr.strip()[-1500:]}')
    return result.stdout


def trivy(*arguments, network=True):
    """Trivy gets the exported image as a file, never the Docker socket.

    It runs as root, but on Linux root without DAC_OVERRIDE can't read the export or write the report in a directory that
    belongs to the calling user. Docker Desktop's file sharing hides that.
    """
    return run(['docker', 'run', '--rm', *([] if network else ['--network', 'none']), '--cap-drop', 'ALL',
                '--cap-add', 'DAC_OVERRIDE', '--security-opt', 'no-new-privileges',
                '-v', f'{CACHE_VOLUME}:/root/.cache', '-v', f'{REPORTS}:/reports',
                '-v', f'{ROOT / ".trivyignore.yaml"}:/trivyignore.yaml:ro', TRIVY, *arguments])


def lint():
    print(f'== Dockerfile ({HADOLINT.split("@")[0]})')
    result = subprocess.run(['docker', 'run', '--rm', '-i', '--network', 'none', HADOLINT, 'hadolint', '--no-color', '-'],
                            input=(ROOT / 'Dockerfile').read_text(), capture_output=True, text=True)
    if result.returncode not in (0, 1) or (result.returncode == 1 and not result.stdout):
        raise CheckError(f'Hadolint failed:\n{result.stderr.strip()}')
    print(result.stdout.strip() or 'no findings')
    return result.returncode == 0


def update_databases(offline, max_age_days):
    if not offline:
        trivy('image', '--download-db-only', '--quiet')
        trivy('image', '--download-java-db-only', '--quiet')
    versions = json.loads(trivy('version', '--format', 'json', network=False))
    now = datetime.datetime.now(datetime.timezone.utc)
    for name, key in (('Vulnerability', 'VulnerabilityDB'), ('Java index', 'JavaDB')):
        if not versions.get(key):
            raise CheckError(f'No {name} database in the cache. Run once without --offline.')
        updated = datetime.datetime.fromisoformat(versions[key]['UpdatedAt'][:19] + '+00:00')
        age = (now - updated).total_seconds() / 86400
        print(f'{name} database: built {updated:%Y-%m-%d %H:%M} UTC, {age:.1f} days old')
        if key == 'VulnerabilityDB' and age > max_age_days:
            raise CheckError(f'The vulnerability database is older than {max_age_days} days, so new findings are missing.')


def scan(service, image):
    print(f'\n== {service}: {image}')
    archive = REPORTS / f'{service}.tar'
    try:
        run(['docker', 'save', image, '-o', str(archive)])
        trivy('image', '--input', f'/reports/{archive.name}', '--scanners', 'vuln,secret', '--list-all-pkgs',
              '--ignorefile', '/trivyignore.yaml', '--show-suppressed', '--skip-db-update', '--skip-java-db-update',
              '--skip-version-check', '--format', 'json', '--output', f'/reports/{service}.json', '--quiet')
    finally:
        archive.unlink(missing_ok=True)

    results = json.loads((REPORTS / f'{service}.json').read_text()).get('Results') or []
    packages = collections.Counter()
    findings, secrets, accepted = [], [], []
    for result in results:
        packages[result.get('Type')] += len(result.get('Packages') or [])
        findings += result.get('Vulnerabilities') or []
        secrets += [(result['Target'], secret['Title']) for secret in result.get('Secrets') or []]
        accepted += result.get('ExperimentalModifiedFindings') or []
    # A scan that doesn't see the packages reports no findings either.
    if not packages['ubuntu'] or not packages['jar']:
        raise CheckError(f'Trivy found no OS or no Java packages in {image} ({dict(packages)}).')

    severities = collections.Counter(finding['Severity'] for finding in findings)
    print(f'packages: {packages["ubuntu"]} OS, {packages["jar"]} Java')
    print('findings:', ', '.join(f'{severities[name]} {name.lower()}'
                                 for name in ('CRITICAL', 'HIGH', 'MEDIUM', 'LOW', 'UNKNOWN')),
          f'({sum(bool(finding.get("FixedVersion")) for finding in findings)} with a fix)')
    for item in accepted:
        print(f'accepted: {item["Finding"].get("VulnerabilityID")} {item["Finding"].get("PkgName")}: {item.get("Statement")}')

    blocking = collections.defaultdict(list)
    for finding in findings:
        if finding['Severity'] in BLOCKING:
            blocking[finding['Severity'], finding['VulnerabilityID'], finding.get('FixedVersion') or 'no fix yet',
                     finding.get('Title', '')].append(f'{finding["PkgName"]} {finding["InstalledVersion"]}')
    for (severity, identifier, fix, title), affected in sorted(blocking.items()):
        print(f'{severity} {identifier}: {title}\n    in {", ".join(sorted(set(affected)))}; fixed in: {fix}')
    for target, title in secrets:
        print(f'SECRET {title} in {target}')
    return not blocking and not secrets


INSPECTION = r'''
echo "unpacked: $(du -xsm / 2>/dev/null | cut -f1) MB, of it JRE $(du -sm "$JAVA_HOME" | cut -f1), libraries $(du -sm /app/lib | cut -f1), agent $(du -sm /app/otel | cut -f1)"
echo "OS packages: $(dpkg-query -W | wc -l), libraries: $(ls /app/lib | wc -l)"
echo "largest libraries:"; ls -lS /app/lib | awk 'NR > 1 && NR < 7 { printf "  %.1f MB %s\n", $5 / 1e6, $9 }'
echo "for other operating systems: $(ls -l /app/lib | awk '$9 ~ /osx|macos|windows/ { n++; s += $5 } END { printf "%d files, %.1f MB", n, s / 1e6 }')"
echo "test or development libraries: $(ls /app/lib | grep -ciE '^(junit|mockito|testcontainers|h2-|spring-boot-(devtools|test))')"
echo "setuid or setgid files: $(find / -xdev -type f -perm /6000 2>/dev/null | wc -l)"
echo "files the service user owns: $(find / -xdev -user 10001 2>/dev/null | wc -l)"
echo "tools: $(for t in bash perl openssl apt-get curl wget python3 gcc pebble; do command -v $t > /dev/null && printf '%s ' $t; done)"
'''


def inspect(service, image):
    print(f'\n== {service}: {image}')
    print('layers above 1 MB:')
    for line in run(['docker', 'history', '--no-trunc', '--format', '{{.Size}}\t{{.CreatedBy}}', image]).splitlines():
        size, _, command = line.partition('\t')
        if size.endswith(('MB', 'GB')):
            print(f'  {size:>7}  {" ".join(command.split())[:100]}')
    print(run(['docker', 'run', '--rm', '--network', 'none', '--user', '0', '--read-only', '--cap-drop', 'ALL', '--cap-add',
               'DAC_READ_SEARCH', '--entrypoint', 'bash', image, '-c', INSPECTION]).strip())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('check', choices=['lint', 'scan', 'inspect', 'all'])
    parser.add_argument('services', nargs='*', metavar='service', help=f'default: {" ".join(SERVICES)}')
    parser.add_argument('--image', default='observability/{service}:local', help='image reference; {service} is replaced')
    parser.add_argument('--offline', action='store_true', help='use the databases in the cache, without updating them')
    parser.add_argument('--max-db-age', type=float, default=3, metavar='DAYS', help='default: %(default)s')
    options = parser.parse_args()
    services = options.services or SERVICES
    if set(services) - set(SERVICES):
        parser.error(f'unknown service; choose from {", ".join(SERVICES)}')

    REPORTS.mkdir(parents=True, exist_ok=True)
    passed = True
    if options.check in ('lint', 'all'):
        passed &= lint()
    if options.check in ('scan', 'all'):
        print(f'\n== Databases ({TRIVY.split("@")[0]})')
        update_databases(options.offline, options.max_db_age)
        for service in services:
            passed &= scan(service, options.image.format(service=service))
    if options.check == 'inspect':
        for service in services:
            inspect(service, options.image.format(service=service))
        return 0
    print('\nPASSED' if passed else '\nFAILED: fix the findings or accept them in .trivyignore.yaml (docs/image-validation.md)')
    return 0 if passed else 1


if __name__ == '__main__':
    try:
        sys.exit(main())
    except CheckError as error:
        print(f'\nCHECK DID NOT WORK: {error}', file=sys.stderr)
        sys.exit(2)
