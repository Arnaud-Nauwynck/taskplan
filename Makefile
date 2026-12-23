# taskplan top-level build. Java parts go through the Maven wrapper (JDK 25 required: set JAVA_HOME,
# or put JAVA_HOME=... in an untracked local.mk). See README.md "Build".
-include local.mk
ifdef JAVA_HOME
export JAVA_HOME
endif

MVNW       := ./mvnw -B
NATIVE_IMG := $(if $(JAVA_HOME),$(JAVA_HOME)/bin/native-image,native-image)
HAS_UI     := $(wildcard ui/package.json)

.PHONY: help build test lint format server cli cli-native ui run-local clean

help: ## List targets
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  %-12s %s\n", $$1, $$2}'

build: ## Build everything (server jar, CLI, UI when present) without running tests
	$(MVNW) -q package -DskipTests
	@$(MAKE) --no-print-directory cli-launcher
	@$(MAKE) --no-print-directory ui

test: ## Run all tests (unit and Spring context tests)
	$(MVNW) verify
ifneq ($(HAS_UI),)
	cd ui && npm test -- --watch=false
endif

lint: ## Quality gate: formatting check plus compile with warnings as errors
	$(MVNW) -q spotless:check
	$(MVNW) -q compile test-compile

format: ## Reformat Java sources (palantir-java-format)
	$(MVNW) -q spotless:apply

server: ## Build the server jar: server/target/taskplan-server.jar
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

.PHONY: cli-launcher
cli-launcher:
	@mkdir -p cli/bin
	@if [ -x cli/target/taskplan ]; then cp -f cli/target/taskplan cli/bin/taskplan; \
	 else cp -f cli/src/main/scripts/taskplan cli/bin/taskplan && chmod +x cli/bin/taskplan; fi

ui: ## Build the Angular UI (skipped until ui/ exists)
ifneq ($(HAS_UI),)
	cd ui && npm ci && npm run build
else
	@echo "ui/ not created yet: skipping"
endif

run-local: server ## Run the server locally on :8080 with the file backend in .taskplan-data/
	$(if $(JAVA_HOME),$(JAVA_HOME)/bin/java,java) -jar server/target/taskplan-server.jar --taskplan.data-dir=.taskplan-data

clean: ## Remove build outputs
	$(MVNW) -q clean
	rm -rf cli/bin
