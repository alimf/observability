# Docker-based development. `make` lists the targets; README.md ("Make targets") has examples and troubleshooting.
#
# Thin shortcuts: Compose stays the source of truth for image references, ports and project names, so a setting works the
# same from the shell, from .env and as `make <target> NAME=value`. Works with GNU Make 3.81 (macOS).

INFRA := docker compose -f docker-compose.yml
STACK := $(INFRA) -f compose.app.yml

APP_SERVICES := user-service order-service product-service api-gateway

# One or more services, e.g. SERVICE="user-service order-service". Empty = all.
SERVICE ?=
# 0 = stack-up starts existing images (or pulls <SERVICE>_IMAGE) instead of building from source.
BUILD ?= 1
# Seconds infra-up, stack-up and stack-restart wait for the health checks.
WAIT_TIMEOUT ?= 300
# stack-logs: lines per container, and 0 to print them without following.
TAIL ?= 100
FOLLOW ?= 1

UP := up -d --wait --wait-timeout $(WAIT_TIMEOUT)

# The services an image target works on.
IMAGES = $(if $(filter-out $(APP_SERVICES),$(SERVICE)),$(error SERVICE must be one or more of: $(APP_SERVICES)),$(or $(SERVICE),$(APP_SERVICES)))

# Shell: the image reference Compose uses for $$service.
IMAGE_REF = $(STACK) config --format json | python3 -c 'import json, sys; print(json.load(sys.stdin)["services"][sys.argv[1]]["image"])' "$$service"

.DEFAULT_GOAL := help

.PHONY: help
help: ## List the targets
	@awk -F ':.*## ' '/^[a-z-]+:.*## / { printf "  %-22s %s\n", $$1, $$2 }' $(firstword $(MAKEFILE_LIST))
	@echo
	@echo 'Options (NAME=value): SERVICE, BUILD, WAIT_TIMEOUT, TAIL, FOLLOW, IMAGE_PREFIX, IMAGE_TAG, <SERVICE>_IMAGE,'
	@echo 'COMPOSE_PROJECT_NAME. Explained in README.md, "Make targets".'

# --- Images ---------------------------------------------------------------------------------------------------------

.PHONY: image-build
image-build: ## Build the service images from source (Gradle runs inside Docker)
	$(STACK) build $(IMAGES)

.PHONY: image-build-from-jar
image-build-from-jar: ## Build the jars with the local JDK 27, then package them into images
	./gradlew $(IMAGES:%=:services:%:dockerArtifacts)
	@set -e; for service in $(IMAGES); do \
		image=$$($(IMAGE_REF)); \
		echo "== $$service: $$image"; \
		docker build --build-arg SERVICE=$$service --build-arg ARTIFACTS=prebuilt \
			--build-context prebuilt=services/$$service/build/docker -t "$$image" .; \
	done

.PHONY: image-inspect
image-inspect: ## Show size, layers and contents of the images
	@set -e; for service in $(IMAGES); do \
		image=$$($(IMAGE_REF)); \
		python3 scripts/validate_images.py inspect $$service --image "$$image"; \
	done

.PHONY: image-lint
image-lint: ## Check the Dockerfile with Hadolint
	python3 scripts/validate_images.py lint

.PHONY: image-scan
image-scan: ## Scan the images with Trivy; fails on High, Critical and secrets (first run downloads 3.6 GB)
	@status=0; for service in $(IMAGES); do \
		image=$$($(IMAGE_REF)) && python3 scripts/validate_images.py scan $$service --image "$$image" || status=1; \
	done; exit $$status

# --- Infrastructure only (the services run on the host with bootRun) ------------------------------------------------

# Not plain `up --wait`: without the services nothing depends on postgres-init, and Compose then reports its normal end as
# a failure. So its exit code is checked on its own, and the health of everything that keeps running after that.
.PHONY: infra-up
infra-up: ## Start Postgres and the observability tools, and wait until they are healthy
	$(INFRA) up -d
	@$(INFRA) wait postgres-init
	@$(INFRA) $(UP) $$($(INFRA) config --services | grep -v -- '-init$$')

.PHONY: infra-down
infra-down: ## Stop the infrastructure; data volumes are kept
	@test -z "$$($(STACK) ps -q $(APP_SERVICES))" || { \
		echo 'Services are running in containers and need the infrastructure. Use: make stack-down' >&2; exit 1; }
	$(INFRA) down

# --- Whole stack: infrastructure and the four services in containers ------------------------------------------------

.PHONY: stack-up
stack-up: ## Build the images, start everything and wait until it is healthy (BUILD=0: don't build)
	$(STACK) $(UP) $(if $(filter 0,$(BUILD)),--no-build,--build) $(SERVICE)

.PHONY: stack-down
stack-down: ## Stop and remove all containers; data volumes are kept
	$(STACK) down

.PHONY: stack-status
stack-status: ## Show all containers with their state, health and ports
	$(STACK) ps -a

.PHONY: stack-logs
stack-logs: ## Follow the logs (SERVICE=order-service, TAIL=100, FOLLOW=0)
	$(STACK) logs --tail $(TAIL) $(if $(filter 0,$(FOLLOW)),,--follow) $(SERVICE)

# Not `compose restart`: that ignores the health of dependencies, changed settings and rebuilt images.
.PHONY: stack-restart
stack-restart: ## Stop and start in dependency order, with current settings and images, without building
	$(STACK) stop $(SERVICE)
	$(STACK) $(UP) --no-build $(SERVICE)

.PHONY: stack-smoke
stack-smoke: ## Test the running stack: API through the gateway, then traces, metrics and logs
	@gateway=$$($(STACK) port api-gateway 8080) && python3 scripts/smoke_test.py --gateway "http://$$gateway"

.PHONY: compose-validate
compose-validate: ## Check both Compose configurations (syntax, references, variables)
	$(INFRA) config --quiet
	$(STACK) config --quiet

# --- Destructive ----------------------------------------------------------------------------------------------------

.PHONY: stack-destroy-data
stack-destroy-data: ## DELETES all data: databases, metrics, traces, logs. Needs CONFIRM=yes
ifeq ($(CONFIRM),yes)
	$(STACK) down --volumes
else
	@echo 'This stops the stack and permanently deletes these volumes of the Compose project:' >&2
	@$(STACK) config --format json | python3 -c 'import json, sys; [print("  " + v["name"]) for v in json.load(sys.stdin)["volumes"].values()]' >&2
	@echo 'Nothing was deleted. To go ahead: make stack-destroy-data CONFIRM=yes' >&2
	@exit 1
endif
