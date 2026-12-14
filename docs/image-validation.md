# Image validation: Hadolint and Trivy

How the `Dockerfile` and the service images are checked, what the first check found, and what is left.

> **Scope.** Local commands, ready for CI but without a pipeline. Results are from 2026-12-12 for arm64 images, and new
> vulnerabilities are published every day: run the commands for the current state.

## 1. Commands

Needs Docker and Python 3.9+.

```bash
docker compose -f docker-compose.yml -f compose.app.yml build     # the images observability/<service>:local

python3 scripts/validate_images.py all                            # Dockerfile and all four images: the gate
python3 scripts/validate_images.py lint                           # only the Dockerfile
python3 scripts/validate_images.py scan order-service             # only one image
python3 scripts/validate_images.py scan user-service --image registry.example.com/user-service@sha256:<digest>
python3 scripts/validate_images.py inspect                        # size, layers, contents; for reading, never fails
```

`make image-lint`, `make image-scan` and `make image-inspect` run the same checks, on the image references Compose uses
(README, "Make targets"). Make itself exits with 2 for every failure, so use the script where the exit code matters.

| Exit code | Meaning |
|---|---|
| 0 | Passed |
| 1 | Findings: any Hadolint message, a High or Critical vulnerability (with or without a fix) or a secret |
| 2 | The check didn't work: no image, no database, a database older than 3 days, or no packages recognized |

Medium and lower findings are counted but don't fail. Everything is in `build/image-validation/<service>.json`.

## 2. Tools

| Tool | Version | Pinned in |
|---|---|---|
| Hadolint | 2.16.1 | `scripts/validate_images.py`, by version and index digest |
| Trivy | 0.76.2 | the same |

- **Trivy's supply chain was compromised in March 2026** (GHSA-69fq-xp46-6x23: malicious 0.69.4 to 0.69.6). Pins by digest
  weren't affected. 0.76.2 was five weeks old when chosen, and its signature was verified. Do the same for an update:

  ```bash
  docker run --rm ghcr.io/sigstore/cosign/cosign:v3.0.4 verify \
    --certificate-oidc-issuer https://token.actions.githubusercontent.com \
    --certificate-identity-regexp '^https://github.com/aquasecurity/trivy/\.github/workflows/.*@refs/tags/v0\.76\.2$' \
    ghcr.io/aquasecurity/trivy@sha256:<digest>
  ```

- **Little access:** Hadolint gets the Dockerfile on stdin and has no network. Trivy gets an exported image file, never
  the Docker socket. Its container has one capability, `DAC_OVERRIDE`: on Linux it otherwise can't use files of the user
  who runs the script.

## 3. Databases and reproducibility

- Trivy downloads its vulnerability database (rebuilt several times a day) and a Java index (every few days) into the
  Docker volume `observability-trivy-cache`. That takes **3.6 GB** and, the first time, several minutes. Remove it with
  `docker volume rm observability-trivy-cache`.
- The script updates both, prints their build time, and refuses a vulnerability database older than 3 days
  (`--max-db-age`). An old database doesn't fail by itself: it just finds less.
- **The same image can pass today and fail tomorrow**, because the database changes. To repeat a result, use
  `--offline`, which keeps the databases in the cache.
- The images themselves are repeatable: base image by digest, OS updates from a dated Ubuntu snapshot. Two builds without
  cache had identical package versions.

## 4. Results

**Hadolint:** two warnings (SC2336, `cp -r`), fixed with `cp -R`.

**Trivy**, the same for all four images:

| | Critical | High | Medium | Low | Unknown | With a fix |
|---|---|---|---|---|---|---|
| Before | 0 | 4 | 136 | 5 | 6 | 89 |
| After | 0 | 0 | 57 | 5 | 0 | 0 |

Trivy counts every package separately: the 4 High are one CVE, the remaining 62 findings are 27. No secrets. No finding
in the 87 to 157 Java packages per image (but see section 6).

**The High finding, CVE-2026-136270:** privilege escalation in glibc through setuid programs.

- *Exposure:* low. Compose runs the services as UID 10001 without capabilities and with `no-new-privileges`, so setuid
  has no effect. A plain `docker run` doesn't have that protection.
- *A newer base image didn't help:* the latest `27.0.1.1_4-jre-resolute` still had the same packages.
- *Fix:* the runtime stage installs Ubuntu's published updates, 27 packages, all patch releases of the same versions.
  No Java library or JDK version changed.
- *Also:* setuid bits are removed from all programs, and `pebble` is deleted. Canonical's base image includes this
  service manager; it caused all 7 Go findings and nothing here uses it.

**Size**

| Part of order-service | Size |
|---|---|
| JRE | 190 MB |
| Libraries | 119 MB, of it 44 MB `anthropic-java-core` |
| Ubuntu and the packages the base adds | about 160 MB |
| OpenTelemetry agent | 26 MB |

- Unpacked: order-service 493 MB, api-gateway 421 MB. `docker images` shows more, because Docker Desktop adds the
  compressed layers.
- The OS updates add a layer of 88 MB, about 25 MB more to download (order-service: 275 instead of 250 MB). It comes before anything service-specific, so all services share it.
- Nothing unnecessary of ours: no tests, development libraries, build tools, caches or files owned by the service user.
- Possible savings, not done: 6.7 MB of macOS and Windows QUIC libraries in the gateway (a dependency exclusion), and a
  smaller base. Alpine uses musl instead of glibc, so memory (`docs/resource-sizing.md`) and native libraries would
  need testing again.
- `bash` stays, because the health checks need it. `perl`, `openssl` and `apt` come with the base; some of the open
  findings are in them.

## 5. Unresolved findings and exceptions

27 CVEs, Medium or Low, **none with a fix from Ubuntu**:

| Packages | CVEs |
|---|---|
| openssl, libssl3 | 6 |
| GCC runtime (libstdc++, libgcc) | 5 |
| perl-base | 3 |
| glibc, dash, p11-kit, systemd libraries | 2 each |
| dpkg, gpgv, libexpat, login/passwd, coreutils | 1 each |

They weren't analysed one by one. The JVM brings its own TLS and doesn't use OpenSSL; perl, dpkg, gpgv and passwd aren't
run by the services.

**Accepting a High or Critical finding** (`.trivyignore.yaml`, empty today):

1. First look for a fix: new `OS_SNAPSHOT`, new base image, or a newer Spring Boot patch release. Don't override a single
   library version from a BOM unless the project that uses it supports it.
2. If there is none, add an entry with the reason it can't hurt here and an expiry date of at most three months. Name
   the package in `purls`, so the entry doesn't hide the CVE elsewhere.
3. After that date the check fails again.

## 6. What the scan can't see

- **Inside the OpenTelemetry agent.** Its bundled libraries (OkHttp, Jackson, Byte Buddy, ...) are repackaged without
  metadata, so Trivy sees one package. Watch the agent's release notes and keep it current.
- **Severity is Ubuntu's, not NVD's.** Ubuntu rates by its own build, usually lower. Before the fix, one Medium had an NVD
  score of 7 or more (CVE-2026-9538, perl, now fixed).
- **False positives:** none confirmed. Trivy matches versions, not use, so many findings are in code that never runs.
- **The JDK itself** comes from an archive, not a package, so check its version against Oracle's quarterly updates.
- **amd64 images** weren't scanned. The upgrade was tried there too and offers the same 27 updates.
- **The third-party images** in `docker-compose.yml`; several are about two years old.

That the scan finds what it should was checked with a planted Log4j 2.14.1 and a private key: both were reported.

## 7. Maintenance

| When | What |
|---|---|
| A High or Critical finding with a fix in an Ubuntu package | Set `OS_SNAPSHOT` in the `Dockerfile` to the current date, rebuild, scan |
| New Temurin release | Replace both base digests and set `OS_SNAPSHOT` to a date after it |
| Every few weeks | Run `all`, update the tools (section 2), delete expired exceptions |

**For CI later:** the steps are `./gradlew build`, build the images, `validate_images.py all`. The exit code is the
result, `build/image-validation/*.json` are the artifacts, and the Trivy cache volume should be kept between runs. Also run
it on a schedule, since findings appear without a code change. Decide then who handles a High finding without a fix,
because it blocks unrelated changes.
