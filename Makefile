# taskplan top-level build. Java parts go through the Maven wrapper (JDK 25 required: set JAVA_HOME,
# or put JAVA_HOME=... in an untracked local.mk). See README.md "Build".
-include local.mk
ifdef JAVA_HOME
export JAVA_HOME
endif

MVNW       := ./mvnw -B
NATIVE_IMG := $(if $(JAVA_HOME),$(JAVA_HOME)/bin/native-image,native-image)
HAS_UI     := $(wildcard ui/package.json)

# Release packaging (cli-release). The version comes from the root pom; the host platform names the archive.
VERSION    := $(shell sed -n '0,/<version>/s:.*<version>\([^<]*\)</version>.*:\1:p' pom.xml)
DIST_DIR   := dist
HOST_OS    := $(shell case "$$(uname -s)" in (Linux) echo linux;; (Darwin) echo macos;; (MINGW*|MSYS*|CYGWIN*) echo windows;; (*) uname -s | tr '[:upper:]' '[:lower:]';; esac)
HOST_ARCH  := $(shell case "$$(uname -m)" in (x86_64|amd64) echo amd64;; (aarch64|arm64) echo arm64;; (*) uname -m;; esac)
ifeq ($(HOST_OS),windows)
EXE_EXT    := .exe
ARCHIVE_EXT := zip
else
EXE_EXT    :=
ARCHIVE_EXT := tar.gz
endif
# Linux release binaries are linked statically against musl when a musl toolchain is present (GraalVM --libc=musl).
ifeq ($(HOST_OS),linux)
ifneq ($(shell command -v musl-gcc 2>/dev/null),)
NATIVE_PROFILES := native,native-musl
endif
endif
NATIVE_PROFILES ?= native
ARCHIVE    := taskplan_$(VERSION)_$(HOST_OS)_$(HOST_ARCH).$(ARCHIVE_EXT)
PORTABLE_JAR := taskplan_$(VERSION)_portable.jar
CHECKSUMS  := taskplan_$(VERSION)_checksums.txt

.PHONY: help build test test-e2e codegen lint format server cli cli-native cli-release ui image image-runner helm-test run-local clean

help: ## List targets
	@grep -E '^[a-z0-9-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  %-12s %s\n", $$1, $$2}'

build: ## Build everything (UI, server jar, CLI) without running tests
	@$(MAKE) --no-print-directory ui
	$(MVNW) -q package -DskipTests
	@$(MAKE) --no-print-directory cli-launcher

test: ## Run all tests (unit and Spring context tests)
	$(MVNW) verify
ifneq ($(HAS_UI),)
	cd ui && npm test -- --watch=false
endif

codegen: ## Export api/openapi.json from the server, then regenerate the Java models and the TypeScript client
	$(MVNW) -q test -pl server -am -Dtest=OpenApiSnapshotTest -Dsurefire.failIfNoSpecifiedTests=false -Dtaskplan.openapi.update=true
	$(MVNW) -q test -pl client -Dtest=ModelsAreCurrentTest -Dtaskplan.codegen.update=true
ifneq ($(HAS_UI),)
	cd ui && npm run codegen
endif

# CLI golden tests against a real server (cli/src/test/java/org/taskplan/cli/e2e). The native executable is tested when
# cli/bin/taskplan is one (see cli-native), else the portable jar. UPDATE_GOLDENS=1 rewrites cli/src/test/testdata/golden.
CLI_UNDER_TEST = $(shell if [ -f cli/bin/taskplan ] && [ "$$(head -c 2 cli/bin/taskplan | od -An -tx1 | tr -d ' ')" != 2321 ]; then echo $(abspath cli/bin/taskplan); fi)

test-e2e: ## CLI golden tests: builds the server jar, runs the CLI against a real server (UPDATE_GOLDENS=1 to regenerate)
	$(MVNW) -q package -pl server -am -DskipTests
	$(MVNW) verify -Pe2e -pl cli -am -Dtaskplan.server.jar=$(abspath server/target/taskplan-server.jar) \
	  $(if $(CLI_UNDER_TEST),-Dtaskplan.cli.binary=$(CLI_UNDER_TEST)) $(if $(UPDATE_GOLDENS),-Dgolden.update=true)

lint: ## Quality gate: formatting check plus compile with warnings as errors
	$(MVNW) -q spotless:check
	$(MVNW) -q compile test-compile

format: ## Reformat Java sources (palantir-java-format)
	$(MVNW) -q spotless:apply

server: ui ## Build the server jar (with the UI, unless SKIP_UI=1): server/target/taskplan-server.jar
	$(MVNW) -q package -pl server -am -DskipTests

cli: ## Build the taskplan CLI: native when GraalVM native-image is available, else jar + launcher; entry point cli/bin/taskplan
	@if [ -x "$(NATIVE_IMG)" ] || command -v native-image >/dev/null 2>&1; then \
	  $(MAKE) --no-print-directory cli-native; \
	else \
	  echo "native-image not found: building the portable jar (see taskplan-54x)"; \
	  $(MVNW) -q package -pl cli -am -DskipTests && $(MAKE) --no-print-directory cli-launcher; \
	fi

cli-native: ## Build the native executable cli/target/taskplan (needs GraalVM for JDK 25 as JAVA_HOME)
	$(MVNW) -q package -Pnative -pl cli -am -DskipTests
	mkdir -p cli/bin && cp -f cli/target/taskplan cli/bin/taskplan

cli-release: ## Release artifacts in dist/: host-platform native archive, portable jar, checksums (needs GraalVM native-image)
	@if [ -z "$$(command -v $(NATIVE_IMG) 2>/dev/null)" ] && [ -z "$$(command -v native-image 2>/dev/null)" ]; then \
	  echo "cli-release: GraalVM native-image not found (set JAVA_HOME to GraalVM for JDK 25); see the build matrix in README.md" >&2; exit 1; fi
	$(MVNW) -q package $(addprefix -P,$(NATIVE_PROFILES)) -pl cli -am -DskipTests
	rm -rf $(DIST_DIR) && mkdir -p $(DIST_DIR)/stage
	cp -f cli/target/taskplan$(EXE_EXT) $(DIST_DIR)/stage/taskplan$(EXE_EXT)
ifeq ($(ARCHIVE_EXT),zip)
	cd $(DIST_DIR)/stage && zip -q ../$(ARCHIVE) taskplan$(EXE_EXT)
else
	tar -C $(DIST_DIR)/stage -czf $(DIST_DIR)/$(ARCHIVE) taskplan$(EXE_EXT)
endif
	cp -f cli/target/taskplan.jar $(DIST_DIR)/$(PORTABLE_JAR)
	rm -rf $(DIST_DIR)/stage
	cd $(DIST_DIR) && if command -v sha256sum >/dev/null 2>&1; then sha256sum $(ARCHIVE) $(PORTABLE_JAR); else shasum -a 256 $(ARCHIVE) $(PORTABLE_JAR); fi > $(CHECKSUMS)
	@echo "cli-release: $(DIST_DIR)/$(ARCHIVE), $(DIST_DIR)/$(PORTABLE_JAR), $(DIST_DIR)/$(CHECKSUMS)"

.PHONY: cli-launcher
cli-launcher:
	@mkdir -p cli/bin
	@if [ -x cli/target/taskplan ]; then cp -f cli/target/taskplan cli/bin/taskplan; \
	 else cp -f cli/src/main/scripts/taskplan cli/bin/taskplan && chmod +x cli/bin/taskplan; fi

ui: ## Build the Angular UI into server/src/main/resources/static (SKIP_UI=1 to skip)
ifneq ($(HAS_UI),)
ifeq ($(SKIP_UI),)
	cd ui && npm ci && npm run build
	rm -rf server/src/main/resources/static
	mkdir -p server/src/main/resources/static
	cp -r ui/dist/taskplan-ui/browser/. server/src/main/resources/static/
else
	@echo "SKIP_UI set: not building the UI"
endif
else
	@echo "ui/ not created yet: skipping"
endif

# OCI image of the server (server/docker/Dockerfile). Engine: docker if present, else podman; override with CONTAINER_ENGINE=.
# Built locally only (no push: no registry configured). Tag defaults to taskplan-server:<version>.
CONTAINER_ENGINE ?= $(if $(shell command -v docker 2>/dev/null),docker,podman)
IMAGE            ?= taskplan-server:$(VERSION)

image: server ## Build the server OCI image taskplan-server:<version> (needs docker or podman; no push)
	$(CONTAINER_ENGINE) build $(if $(filter podman,$(CONTAINER_ENGINE)),--format docker) -f server/docker/Dockerfile -t $(IMAGE) server/target
	@echo "image: $(IMAGE)"

# OCI image of the runner (cli/docker/Dockerfile), from the portable CLI jar.
RUNNER_IMAGE     ?= taskplan-runner:$(VERSION)

image-runner: ## Build the runner OCI image taskplan-runner:<version> (needs docker or podman; no push)
	$(MVNW) -q package -pl cli -am -DskipTests
	$(CONTAINER_ENGINE) build $(if $(filter podman,$(CONTAINER_ENGINE)),--format docker) -f cli/docker/Dockerfile -t $(RUNNER_IMAGE) cli/target
	@echo "image: $(RUNNER_IMAGE)"

helm-test: ## helm lint and helm template tests of the chart in deploy/helm (needs helm)
	sh deploy/helm/test.sh

run-local: server ## Run the server locally on :8080 with the file backend in .taskplan-data/
	$(if $(JAVA_HOME),$(JAVA_HOME)/bin/java,java) -jar server/target/taskplan-server.jar --taskplan.data-dir=.taskplan-data

clean: ## Remove build outputs
	$(MVNW) -q clean
	rm -rf cli/bin
