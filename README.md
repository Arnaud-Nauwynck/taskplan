# taskplan

A task DAG tracker for AI agents, an alternative to Beads, Linear, Jira and GitHub Issues, designed like Kubernetes: a minimal, generic API server (create / get / list / replace / merge-patch / delete / watch over flat JSON resources identified by `type` + `plan` + `id`), with tasks, comments, claims (leases), the ready computation and scheduling built on top as resource types, admission hooks and operators.

Specifications: [PRD.md](PRD.md) (product) and [PRD-technical.md](PRD-technical.md) (implementation). Work is tracked with [beads](https://github.com/gastownhall/beads): `bd ready`.

## Layout

| Path | What |
| --- | --- |
| `pom.xml`, `mvnw` | Root Maven build (reactor of the Java modules) and Maven wrapper |
| `server/` | API server: Spring Boot 4, JDK 25, Spring MVC on virtual threads. Package `org.taskplan.server` |
| `cli/` | The `taskplan` command (CLI and runner): Java, picocli, no Spring, shipped as a GraalVM native executable. Package `org.taskplan.cli` |
| `client/` | Spring-free code shared by the CLI, the runner and external operators (JSON mapping, API models, HTTP client). Package `org.taskplan.client` |
| `ui/` | Angular web UI, served by the server |
| `api/` | Committed OpenAPI snapshot used for client code generation |
| `docs/` | Further documentation |

## Build

Requirements: JDK 25 (`JAVA_HOME` must point to it; the build fails fast otherwise), GNU make. Maven comes from the wrapper. For the native CLI: GraalVM for JDK 25 with `native-image` as `JAVA_HOME`. For the UI (later): Node.js LTS.

To avoid exporting `JAVA_HOME` in every shell, put it in an untracked `local.mk`:

```make
JAVA_HOME = /path/to/jdk-25
```

| Command | Does |
| --- | --- |
| `make build` | Server jar, CLI and UI (when present), no tests |
| `make test` | All tests (`./mvnw verify`) |
| `make lint` | Formatting check (palantir-java-format via Spotless) and compilation with warnings as errors |
| `make format` | Reformat the Java sources |
| `make codegen` | Regenerate `api/openapi.json` and the clients generated from it (see [Code generation](#code-generation)) |
| `make server` | `server/target/taskplan-server.jar` |
| `make cli` | `cli/bin/taskplan`: the native executable when `native-image` is available, else a launcher for `cli/target/taskplan.jar` |
| `make cli-native` | Force the native build (`cli/target/taskplan`) |
| `make run-local` | Run the server on http://localhost:8080 with its data in `.taskplan-data/` |

Single module: `./mvnw -pl server verify`, `./mvnw -pl cli -am verify`.

## Code generation

The server's OpenAPI document is the contract. After changing the API or a built-in type, run `make codegen` and commit the result. It writes, in order:

1. `api/openapi.json`: the document the server serves for the built-in types;
2. `client/src/main/java/org/taskplan/client/model/`: Java records, and their native-image reflection configuration;
3. `ui/src/app/api/`: TypeScript models and the Angular `ApiService` (`npm run codegen` in `ui/` redoes only this step).

Generated files are not edited by hand. Tests fail when one is stale: the first two in `./mvnw verify`, the TypeScript in `npm test` (both part of `make test`).

## Try it

```sh
make cli && cli/bin/taskplan version
make run-local   # then: curl localhost:8080/actuator/health
```
