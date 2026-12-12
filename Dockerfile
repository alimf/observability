# syntax=docker/dockerfile:1.29.0@sha256:572cebbc2b15e6f84c077742952674889cb63cd5e9b80abdffcbe587b6f19183
#
# One image definition for every service (api-gateway, user-service, order-service, product-service).
# Background and decisions: docs/dockerization.md.
#
# Two ways to get the jar, one runtime image:
#
#   1. From source (default): Gradle builds the jar inside the builder stage.
#        docker build --build-arg SERVICE=user-service -t observability/user-service:local .
#
#   2. From a prebuilt jar (CI): build it first, then hand its build/docker/ folder over as the "prebuilt" context.
#        ./gradlew :services:user-service:dockerArtifacts
#        docker build --build-arg SERVICE=user-service --build-arg ARTIFACTS=prebuilt \
#          --build-context prebuilt=services/user-service/build/docker -t observability/user-service:local .
#
# Both paths produce the same layout (the Gradle task `dockerArtifacts`): app.jar, otel/opentelemetry-javaagent.jar
# and otel/agent.properties. Tests don't run here; they run in `./gradlew build` (Testcontainers needs Docker).
#
# Base images are Docker Official Images (Eclipse Temurin), pinned to a version tag and its multi-platform index
# digest. To update one: `docker buildx imagetools inspect eclipse-temurin:<tag>` and replace both. Then set OS_SNAPSHOT
# below to the current date and run `python3 scripts/validate_images.py all` (docs/image-validation.md).

# "source" or "prebuilt": which stage supplies the artifacts.
ARG ARTIFACTS=source
ARG JDK_IMAGE=eclipse-temurin:27.0.1.1_4-jdk-resolute@sha256:7999c21b1f4d0051f35396f3d663e27d9b0d2d44bbd5b8fb5416d20e75f809d2
ARG RUNTIME_IMAGE=eclipse-temurin:27.0.1.1_4-jre-resolute@sha256:bd068e7b279fc6a3069b4a115aa273a7785ef7374e4503fe48955ef5c5e22449

# The jar is platform-independent bytecode, so it is built and unpacked once on the build machine's own platform
# (no emulation when building for another CPU); only the runtime stage is per target platform.
# The same JDK 27 runs Gradle, compiles and unpacks the jar.
FROM --platform=$BUILDPLATFORM ${JDK_IMAGE} AS jdk

# --- Path 1: build from source ----------------------------------------------------------------------------------
# Gradle runs on the image's JDK 27, which is also the build's toolchain.
FROM jdk AS source-build
ENV GRADLE_USER_HOME=/gradle-home
WORKDIR /workspace
COPY gradlew settings.gradle build.gradle ./
COPY gradle/wrapper gradle/wrapper
COPY deploy/otel/agent.properties deploy/otel/agent.properties
COPY libs libs
COPY services services
ARG SERVICE
# The cache mount keeps the Gradle distribution and dependencies between builds; it never ends up in an image.
RUN --mount=type=cache,id=gradle-home,target=/gradle-home \
    test -n "${SERVICE}" || { echo 'Set --build-arg SERVICE=<service>, e.g. user-service' >&2; exit 1; }; \
    ./gradlew --no-daemon --console=plain ":services:${SERVICE}:dockerArtifacts" \
 && cp -R "services/${SERVICE}/build/docker" /artifacts

FROM scratch AS source
COPY --from=source-build /artifacts/ /

# --- Path 2: prebuilt artifacts -----------------------------------------------------------------------------------
# Replaced by `--build-context prebuilt=services/<service>/build/docker`. Without it this stage is empty and the
# build stops at the app.jar check below.
FROM scratch AS prebuilt

# --- Shared from here on ------------------------------------------------------------------------------------------
FROM ${ARTIFACTS} AS artifacts

# Spring Boot's layered extraction: dependencies (large, rarely change) and the application (small, changes on every
# commit) end up in separate image layers, so a code change rebuilds, pushes and pulls only a few hundred KB. The
# extracted form (app.jar + lib/) also starts faster than the nested jar and is what CDS/AOT caching needs later.
FROM jdk AS layers
WORKDIR /layers
# SERVICE names the image and its service.name, so the prebuilt path needs it too.
ARG SERVICE
RUN --mount=type=bind,from=artifacts,target=/artifacts \
    test -n "${SERVICE}" || { echo 'Set --build-arg SERVICE=<service>, e.g. user-service' >&2; exit 1; }; \
    test -f /artifacts/app.jar || { echo 'No app.jar in the artifacts (prebuilt: pass --build-context prebuilt=services/<service>/build/docker)' >&2; exit 1; }; \
    java -Djarmode=tools -jar /artifacts/app.jar extract --layers --destination /layers \
 && mkdir -p dependencies spring-boot-loader snapshot-dependencies application \
 && cp -R /artifacts/otel /otel

FROM ${RUNTIME_IMAGE} AS runtime
# Ubuntu security updates released after the base image was built. From a dated archive snapshot, so a rebuild installs the
# same versions. The base also brings two things no service uses: pebble, a service manager with its own Go library
# findings, and setuid programs, which only serve to gain privileges. Before ARG SERVICE, so that all services share this
# one layer.
ARG OS_SNAPSHOT=20261212T120000Z
RUN apt-get update --snapshot "${OS_SNAPSHOT}" \
 && DEBIAN_FRONTEND=noninteractive apt-get upgrade --yes --no-install-recommends --snapshot "${OS_SNAPSHOT}" \
 && rm -rf /var/lib/apt/lists/* /var/cache/apt/*.bin /var/log/apt /var/log/dpkg.log /usr/bin/pebble \
 && find / -xdev -type f -perm /6000 -exec chmod a-s {} +

ARG SERVICE
ARG RUNTIME_IMAGE
ARG VERSION=dev
ARG REVISION=unknown
ARG CREATED=
ARG SOURCE=https://github.com/alimf/observability
LABEL org.opencontainers.image.title="${SERVICE}" \
      org.opencontainers.image.description="${SERVICE} of the observability sample (Spring Boot, OpenTelemetry Java agent)" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.created="${CREATED}" \
      org.opencontainers.image.source="${SOURCE}" \
      org.opencontainers.image.url="${SOURCE}" \
      org.opencontainers.image.base.name="${RUNTIME_IMAGE}"

# A dedicated system user without a home or login shell. /app stays owned by root, so the app can't change its code.
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin app

WORKDIR /app
# Least to most frequently changed, so the large layers are reused.
COPY --from=layers /layers/dependencies/ ./
COPY --from=layers /layers/spring-boot-loader/ ./
COPY --from=layers /layers/snapshot-dependencies/ ./
COPY --from=layers /otel/ ./otel/
COPY --from=layers /layers/application/ ./

USER 10001:10001

# service.name must equal the Gradle project name: the Prometheus `job` label in alerts and dashboards depends on it.
# JAVA_TOOL_OPTIONS holds the JVM defaults; setting it at run time replaces them. To add or override single flags, set
# JDK_JAVA_OPTIONS instead: the java launcher applies it after JAVA_TOOL_OPTIONS. Always run with a memory limit.
# 35%, not the often-quoted 75%: metaspace, code cache, stacks and the OTel agent take 200-320 MiB outside the heap, most
# of a container this small. MALLOC_ARENA_MAX caps glibc's per-thread arenas, 55-85 MiB of fragmentation per service.
# Measurements and how to resize: docs/resource-sizing.md.
ENV OTEL_SERVICE_NAME=${SERVICE} \
    MALLOC_ARENA_MAX=2 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=35 -XX:+ExitOnOutOfMemoryError"

# Exec form: no shell in between, so the JVM is PID 1 and gets SIGTERM itself for Spring's graceful shutdown.
# Arguments to `docker run` are passed to the application (e.g. --server.port=9000).
ENTRYPOINT ["java", \
            "-javaagent:/app/otel/opentelemetry-javaagent.jar", \
            "-Dotel.javaagent.configuration-file=/app/otel/agent.properties", \
            "-jar", "/app/app.jar"]
