# taskplan

A task DAG tracker for AI agents, an alternative to Beads, Linear, Jira and GitHub Issues, designed like Kubernetes: a minimal, generic API server (create / get / list / replace / merge-patch / delete / watch over flat JSON resources identified by `type` + `plan` + `id`), with tasks, comments, claims (leases), the ready computation and scheduling built on top as resource types, admission hooks and operators.

Specifications: [PRD.md](PRD.md) (product) and [PRD-technical.md](PRD-technical.md) (implementation). Work is tracked with [beads](https://github.com/gastownhall/beads): `bd ready`.

## Layout

| Path | What |
| --- | --- |
| `pom.xml`, `mvnw` | Root Maven build (reactor of the Java modules) and Maven wrapper |
| `server/` | API server: Spring Boot 4, JDK 25, Spring MVC on virtual threads. Package `org.taskplan.server` |
| `cli/` | The `taskplan` command (CLI and runner): Java, picocli, no Spring, shipped as a GraalVM native executable. Package `org.taskplan.cli` |
| `client/` | Spring-free code shared by the CLI, the runner and external operators (JSON mapping, API models, HTTP client, informer). Package `org.taskplan.client` |
| `operator-sdk/` | Java SDK for out-of-process operators: rate-limited work queue, reconciler, lease-based leader election, controller. No Spring. Package `org.taskplan.operator` |
| `examples/operator-hello/` | Example operator built on the SDK (labels each new `greeting`) |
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
| `make cli-release` | Release archive, portable jar and checksums in `dist/` (see [Release artifacts](#release-artifacts)) |
| `make run-local` | Run the server on http://localhost:8080 with its data in `.taskplan-data/` |

Single module: `./mvnw -pl server verify`, `./mvnw -pl cli -am verify`.

### Release artifacts

`make cli-release` builds into `dist/` (git-ignored) for the host platform only:

- `taskplan_<ver>_<os>_<arch>.tar.gz` (`.zip` on Windows): the native `taskplan` executable; on Linux with `musl-gcc` installed it is linked statically against musl;
- `taskplan_<ver>_portable.jar`: the fat jar, runnable with any JDK 25 (`java -jar`), the fallback for platforms without a native build;
- `taskplan_<ver>_checksums.txt`: SHA-256 of the archive and the jar.

`<ver>` is the Maven project version; `taskplan version` prints the version and the git commit it was built from. GraalVM `native-image` cannot cross-compile, so each platform is built on that platform (a CI matrix comes later). The release targets:

| os | arch | archive | build host |
| --- | --- | --- | --- |
| linux | amd64 | `taskplan_<ver>_linux_amd64.tar.gz` (static, musl) | x86_64 Linux with GraalVM and `musl-gcc` |
| linux | arm64 | `taskplan_<ver>_linux_arm64.tar.gz` (static, musl) | aarch64 Linux with GraalVM and `musl-gcc` |
| macos | amd64 | `taskplan_<ver>_macos_amd64.tar.gz` | Intel macOS with GraalVM |
| macos | arm64 | `taskplan_<ver>_macos_arm64.tar.gz` | Apple silicon macOS with GraalVM |
| windows | amd64 | `taskplan_<ver>_windows_amd64.zip` | x86_64 Windows with GraalVM (Visual Studio build tools) |
| windows | arm64 | `taskplan_<ver>_windows_arm64.zip` | arm64 Windows with GraalVM |

Every platform can also use `taskplan_<ver>_portable.jar` from the same release. No publishing step yet: there is no remote.

## Kubernetes

A Helm chart (server with the file or PostgreSQL backend, runner StatefulSets, Ingress) is in `deploy/helm/`; see [deploy/helm/README.md](deploy/helm/README.md).

## Operators (Java SDK)

A third-party operator is a separate process that watches resources through an informer and writes back through the public API (PRD.md, Operators). The SDK in `operator-sdk/` (artifact `taskplan-operator-sdk`, no Spring) provides:

- `org.taskplan.client.informer.SharedInformer`: list, watch, resume, relist on 410 (from `client/`).
- `org.taskplan.operator.RateLimitedWorkQueue`: dedup of queued keys, one in-flight reconcile per key, requeue with exponential backoff (5 ms doubling, capped at 1000 s), delayed requeue.
- `org.taskplan.operator.Reconciler`: level-based, idempotent `reconcile(key)`, returning `done`, `rateLimited` or `requeueAfter(duration)`.
- `org.taskplan.operator.LeaderElector`: leader election through the lease `operator.<name>` in the root plan (create to acquire, merge-patch with `If-Match` every TTL/3 to renew, released on close), so only one replica reconciles.
- `org.taskplan.operator.Controller`: informers feed the queue through the keys their events map to; workers run only while the replica leads.

See `examples/operator-hello` for a complete operator: it registers the type `greeting` and sets the label `greeted=true` on each greeting. Build it with `./mvnw -pl examples/operator-hello -am package`, then run it with `TASKPLAN_SERVER`, `TASKPLAN_PLAN` and optionally `TASKPLAN_TOKEN` (a service account allowed to write `type` and `lease` in the root plan, with `lead-operator` on `lease`, and `greeting` in the plan). Run the `main` class `org.taskplan.examples.hello.HelloOperator` from the module's classpath.

Limits in this version: a restarted replica waits for its previous lease to expire before it can lead again (the lease holder is the token's principal, which the SDK does not know); there is no metrics exporter yet, only the `Controller.Metrics` hook.

## Code generation

The server's OpenAPI document is the contract. After changing the API or a built-in type, run `make codegen` and commit the result. It writes, in order:

1. `api/openapi.json`: the document the server serves for the built-in types;
2. `client/src/main/java/org/taskplan/client/model/`: Java records, and their native-image reflection configuration;
3. `ui/src/app/api/`: TypeScript models and the Angular `ApiService` (`npm run codegen` in `ui/` redoes only this step).

Generated files are not edited by hand. Tests fail when one is stale: the first two in `./mvnw verify`, the TypeScript in `npm test` (both part of `make test`).

## UI browser tests

```sh
cd ui
npx playwright install chromium   # once
npm run e2e
```

Playwright smoke tests (`ui/e2e/`): login, navigation and plan switching. The API is mocked, so no server is needed; the dev server is started on port 4300. They are not part of `make test`. Set `PLAYWRIGHT_CHROMIUM_EXECUTABLE` to use another Chromium.

## Try it

```sh
make cli && cli/bin/taskplan version
make run-local   # then: curl localhost:8080/actuator/health
```

## Quickstart (local)

One server on this machine, for one user. It listens on 127.0.0.1 only, keeps its data in `$XDG_DATA_HOME/taskplan` (default `~/.local/share/taskplan`) and serves the web UI at the same address.

```sh
make build                              # server jar and CLI
cli/bin/taskplan server --local         # starts the server in the background, port 8080
cli/bin/taskplan --plan demo create --title x   # the client config already holds the URL and the token
cli/bin/taskplan --plan demo list task
```

`taskplan server --local [--data DIR] [--port N]` starts the server jar detached from the CLI, waits until its health endpoint answers, and then:

- writes `url` and `token` into the client config file (`$XDG_CONFIG_HOME/taskplan/config.yaml`, owner-only), keeping its other lines. This replaces any URL and token already there;
- prints `{"url", "token", "dataDir"}` on stdout and the process id and log location on stderr. The server log is `server.log` in the data directory.

The server jar is found through `TASKPLAN_SERVER_JAR`, else `taskplan-server.jar` next to the CLI, else `server/target/taskplan-server.jar` of this checkout. Starting needs a Java 25 runtime (`JAVA_HOME`, or `java` on the PATH). Running `--local` again while a server answers on the port is refused. The Docker variant (`--docker`) is not implemented yet: no container image is published.
