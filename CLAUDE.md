# Project Instructions for AI Agents

This file provides instructions and context for AI coding agents working on this project.

@AGENTS.md

## Build & Test

JDK 25 is required and is not the default `java` on the dev host. Use GraalVM CE 25, which also ships `native-image` (needs gcc and zlib headers, present on the host):

```bash
export JAVA_HOME=/mnt/a_4t/homeData/arnaud/devtools/jdk/graalvm-community-25.6.5.1+2.1
export PATH="$JAVA_HOME/bin:$PATH"   # only needed to call java / native-image directly
```

(or put `JAVA_HOME = ...` in an untracked `local.mk`, used by `make` only). Plain Temurin (`.../devtools/jdk/jdk-25.0.4.1+1`) also builds everything except the native CLI: `make cli` then falls back to the jar. Maven 3.9 comes from the wrapper (`./mvnw`).

```bash
make build        # server jar + CLI (+ UI later), no tests
make test         # ./mvnw verify: all tests
make lint         # spotless:check + compile with -Werror
make format       # spotless:apply (palantir-java-format); run before committing
make cli          # cli/bin/taskplan (native if native-image is available, else jar launcher)
make run-local    # server on :8080, data in .taskplan-data/
./mvnw -pl server verify          # one module
./mvnw -pl cli -am verify         # CLI and the client module it depends on
```

## Architecture Overview

- `server/` (`org.taskplan.server`): Spring Boot 4 on JDK 25, Spring MVC with virtual threads. Generic API server: resource envelope, storage SPI (file backend first), plans, watch, admission chain, security, built-in operators, MCP. Sub-packages `api`, `core`, `store.file`, `store.pg`, `admission`, `security`, `operators`, `mcp`.
- `cli/` (`org.taskplan.cli`): the single `taskplan` executable (CLI and runner), picocli, no Spring, built as a GraalVM native image (`-Pnative`), with a portable fat jar as fallback.
- `client/` (`org.taskplan.client`): Spring-free code shared by the CLI, runner and external operators (JSON mapping now; API models and HTTP client and informer later).
- `ui/` (Angular, later), `api/` (OpenAPI snapshot, later). Specs: `PRD.md`, `PRD-technical.md`.

## Conventions & Patterns

- Root Maven reactor; versions centralised in the root `pom.xml` (Spring Boot BOM imported for dependency versions only; the CLI and client never depend on Spring).
- Jackson 3 (`tools.jackson.*`) everywhere.
- Compiler runs with `-Xlint:all -Werror`; formatting is enforced by Spotless (palantir-java-format).
- CLI output contract: stdout carries only JSON; usage and diagnostics go to stderr. Keep CLI code native-image friendly (no runtime reflection beyond what picocli-codegen generates; prefer maps or registered records for JSON).
