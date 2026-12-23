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
| `ui/` | Angular web UI, served by the server (not created yet) |
| `api/` | Committed OpenAPI snapshot used for client code generation (not created yet) |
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
| `make server` | `server/target/taskplan-server.jar` |
| `make cli` | `cli/bin/taskplan`: the native executable when `native-image` is available, else a launcher for `cli/target/taskplan.jar` |
| `make cli-native` | Force the native build (`cli/target/taskplan`) |
| `make run-local` | Run the server on http://localhost:8080 with its data in `.taskplan-data/` |

Single module: `./mvnw -pl server verify`, `./mvnw -pl cli -am verify`.

## Try it

```sh
make cli && cli/bin/taskplan version
make run-local   # then: curl localhost:8080/actuator/health
```
