# taskplan developer's guide

This guide is for people who change or extend taskplan: the server, the CLI, the client library, operators and the web UI. It describes the code as it is in this repository. Where the design documents differ from the code, this guide says so (section 12).

For the product view see [PRD.md](PRD.md). For the design rationale and the open decisions see [PRD-technical.md](PRD-technical.md). For using the tool see [GETTING-STARTED.md](GETTING-STARTED.md).

Contents:

1. [Architecture at a glance](#1-architecture-at-a-glance)
2. [Repository layout and modules](#2-repository-layout-and-modules)
3. [The server](#3-the-server)
4. [Resource model and the generic API](#4-resource-model-and-the-generic-api)
5. [Write path](#5-write-path)
6. [Storage backends](#6-storage-backends)
7. [Watch](#7-watch)
8. [Admission](#8-admission)
9. [Security](#9-security)
10. [Built-in operators and the reconcile framework](#10-built-in-operators-and-the-reconcile-framework)
11. [CLI, client library, runner, and the operator SDK](#11-cli-client-library-runner-and-the-operator-sdk)
12. [Known gaps between design and code](#12-known-gaps-between-design-and-code)
13. [Build, test, code generation](#13-build-test-code-generation)
14. [Deployment](#14-deployment)
15. [Conventions](#15-conventions)

---

## 1. Architecture at a glance

taskplan is a generic resource server (create, get, list, replace, merge-patch, delete, watch) over JSON resources identified by `type` + `plan` + `id`. Tasks, comments, leases, workspaces and so on are ordinary types registered on top of it. Behaviour such as readiness, scheduling and DAG validation is done by operators that talk to the server through its public API.

```mermaid
flowchart LR
    subgraph Clients
        CLI["taskplan CLI<br/>(cli/, picocli)"]
        UI["Web UI<br/>(ui/, Angular)"]
        AG["AI agents<br/>(via CLI or MCP)"]
        EXT["External operators<br/>(operator-sdk/)"]
    end

    subgraph Server["taskplan server (server/, Spring Boot 4, JDK 25)"]
        API["REST API<br/>/api/v1/plans/{plan}/{type}"]
        MCP["MCP endpoint<br/>/mcp"]
        WATCH["Watch streams<br/>NDJSON / SSE"]
        ADM["Admission chain"]
        SEC["Security<br/>bearer, OIDC, RBAC"]
        CORE["Generic core<br/>(core/, types, selectors)"]
        OPS["Built-in operators<br/>ready, dag, pool, scheduler,<br/>health, gc, webhook"]
        STORE[("ResourceStore SPI")]
    end

    FILE[("File backend<br/>log + snapshots<br/>local disk")]
    PG[("PostgreSQL backend<br/>resource / event / audit")]

    CLI --> API
    AG --> MCP
    AG --> CLI
    UI --> API
    UI --> WATCH
    EXT --> API
    EXT --> WATCH
    API --> SEC --> ADM --> CORE
    MCP --> SEC
    WATCH --> SEC
    CORE --> STORE
    OPS -- "in-process ApiClient" --> API
    STORE --> FILE
    STORE --> PG
```

The key design choice: there are no task-specific endpoints in the core. Everything goes through the generic verbs on types, so a new type needs no new code in the core, and built-in operators use the same API as external ones.

---

## 2. Repository layout and modules

The root `pom.xml` is a Maven reactor. The Java modules and their dependencies:

```mermaid
flowchart TD
    CLIENT["client<br/>org.taskplan.client<br/>(no Spring)"]
    SERVER["server<br/>org.taskplan.server<br/>(Spring Boot)"]
    CLI["cli<br/>org.taskplan.cli<br/>(picocli, native image)"]
    SDK["operator-sdk<br/>org.taskplan.operator<br/>(no Spring)"]
    EX["examples/operator-hello"]
    TCK["server-store-tck<br/>store contract tests"]
    UI["ui/ (Angular)<br/>npm, built into server static/"]
    API["api/openapi.json<br/>(generated snapshot)"]

    SERVER --> CLIENT
    CLI --> CLIENT
    SDK --> CLIENT
    EX --> SDK
    TCK --> SERVER
    SERVER -. serves .-> UI
    API -. codegen source .-> CLIENT
    API -. codegen source .-> UI
```

| Path | Package | Role |
| --- | --- | --- |
| `server/` | `org.taskplan.server` | The API server, built-in types, operators, admission, security, storage backends, MCP |
| `client/` | `org.taskplan.client` | Spring-free shared code: JSON mapping, generated models (`model/`), HTTP client and watch (`http/`), `api/` interfaces, `informer/SharedInformer` |
| `cli/` | `org.taskplan.cli` | The `taskplan` command: CLI, runner, MCP bridge, import/export, VCS hooks |
| `operator-sdk/` | `org.taskplan.operator` | Work queue, reconciler, leader elector, controller for out-of-process operators |
| `server-store-tck/` | | Contract test suite every `ResourceStore` backend must pass |
| `examples/operator-hello/` | `org.taskplan.examples.hello` | Minimal operator built on the SDK |
| `ui/` | | Angular SPA; `api/` TypeScript models generated from OpenAPI |
| `api/` | | `openapi.json` snapshot of the built-in types |
| `deploy/helm/` | | Helm chart: server Deployment or StatefulSet, runner StatefulSet, Ingress, ServiceMonitor |

The CLI and the client library have no Spring dependency: that keeps the native image small and start-up fast. Do not add Spring to `client/`, `cli/` or `operator-sdk/`.

---

## 3. The server

### 3.1 Packages

```mermaid
flowchart TB
    subgraph api["api/ HTTP controllers"]
        RC["ResourceController<br/>generic verbs"]
        WC["WatchController"]
        PC["PlanController"]
        TCC["TaskContextController"]
        OAC["OpenApiController"]
        AC["AdminController / TokenController / WhoamiController"]
    end
    subgraph core["core/ domain, no HTTP"]
        RES["Resource, ResourceKey, PlanPath"]
        TC["TypeCatalog, TypeDefinition"]
        RS["ResourceStore (SPI)"]
        MP["MergePatch, JsonDiff, Selectors"]
        IDG["IdGenerator, IdempotencyCache"]
        EXP["ExpiryReaper"]
        ERR["ErrorCode, ApiException"]
    end
    subgraph adm["admission/"]
        AChain["AdmissionChain"]
        AReg["AdmissionHookRegistry"]
        AB["builtin/ (holder check, DAG cycle check, ...)"]
        WH["WebhookClient, CelExpressions"]
    end
    subgraph sec["security/"]
        AUTH["BearerTokenFilter, OidcAuthenticator"]
        AZ["Authorizer, PermissionTable, BuiltinRoles"]
        KEYS["ApiKeys, TokenSigner, ScopedTokens"]
    end
    subgraph st["store/"]
        MEM["memory/ InMemoryResourceStore"]
        FS["file/ FileResourceStore, ResourceIndex, AuditFiles"]
        PGS["pg/ PgResourceStore, PgEventTailer, Flyway migrations"]
    end
    subgraph ops["operators/"]
        OPC["client/ ApiClient, InProcessApiClient, SharedInformer"]
        REC["reconcile/ Controller, RateLimitedWorkQueue, LeaderElection"]
        OP["ready, dag, pool, scheduler, health, gc, webhook"]
    end
    W["watch/ WatchHub, WatchSubscription, WatchFilter"]
    MC["mcp/ McpController, McpTools"]
    OA["openapi/ OpenApiGenerator"]
    MT["metrics/, logging/, ratelimit/"]
    CFG["TaskplanConfiguration<br/>(bean wiring)"]

    RC --> AChain --> RES
    RC --> RS
    RS -.-> MEM & FS & PGS
    RC --> AUTH
    OP --> OPC --> RC
    OP --> REC
    WC --> W --> RS
    MC --> RC
    CFG --> OP
    CFG --> RS
```

`TaskplanConfiguration` is the wiring point: it chooses the store backend by `taskplan.store.backend` (`file` by default, `postgresql` otherwise), creates the operators and registers them.

### 3.2 Configuration

Settings live in `server/src/main/resources/application.yaml` under `taskplan.*`, and most can be overridden by environment variables:

| Property | Default | Meaning |
| --- | --- | --- |
| `taskplan.data-dir` | `.taskplan-data` | File backend directory: log, snapshots, secrets, idempotency records |
| `taskplan.store.backend` | `file` | `file` or `postgresql` (`TASKPLAN_STORE_POSTGRES_URL`, `..._USERNAME`, `..._PASSWORD`) |
| `taskplan.store.file.snapshot-every-writes` / `.snapshot-on-close` | `10000` / `true` | File backend snapshots (0 writes: no periodic ones) |
| `taskplan.store.file.event-retention` / `.retain-revisions` | `24h` / `10000000` | Log segments covered by a snapshot and past either limit are deleted; watches from before get 410 |
| `taskplan.store.file.segment-bytes` | `67108864` | Log segment size; retention deletes whole segments |
| `taskplan.store.postgres.event-retention` / `.retain-revisions` | `24h` / `10000000` | Events past either limit are compacted; watches from before get 410 |
| `taskplan.ids.timezone` | `UTC` | Time zone of the day part of ids |
| `taskplan.admission.cel.cost-limit` | `10000` | CEL evaluation steps per expression hook |
| `taskplan.watch.heartbeat` / `.timeout` | `15s` / `1h` | Keep-alive interval and maximum life of a watch stream |
| `taskplan.rate-limit.*` | per principal class | Token buckets for agents, operators and runners |
| `taskplan.lease.defaultTtl` / `maxTtl` | `PT30M` / `PT24H` | Lease defaults (see section 4.4) |

Virtual threads are enabled (`spring.threads.virtual.enabled=true`); the server uses Spring MVC, not WebFlux. Tracing is off unless `management.tracing.sampling.probability` is raised. Structured JSON logs are written to the console.

---

## 4. Resource model and the generic API

### 4.1 Resource

Every object is a `Resource`: an identity (`type`, `plan`, `id`), system fields set by the server (`version`, `createdTime`, `updatedTime`, `createdBy`, `updatedBy`, `labels`, `expireTime`, `ownerReferences`) and a JSON body whose shape is declared by its type.

```mermaid
classDiagram
    class Resource {
        +String type
        +PlanPath plan
        +String id
        +long version
        +Instant createdTime
        +Instant updatedTime
        +Map labels
        +Instant expireTime
        +List ownerReferences
        +JsonNode body
    }
    class ResourceKey {
        +type
        +plan
        +id
    }
    class TypeDefinition {
        +String name
        +IdStrategy idStrategy
        +Scope scope
        +JsonSchema schema
        +indexedFields
        +textFields
        +printerColumns
        +references
        +boolean builtin
    }
    Resource --> ResourceKey
    Resource --> TypeDefinition : declared by
```

Types are themselves resources (`type`, in the root plan). Registering a type is a write; `TypeCatalog` keeps the in-memory definitions and reloads them when a `type` resource changes. That is how a new type becomes an endpoint without a restart.

### 4.2 Plans

A plan is a dotted path (`a.b.c`) and an isolation unit. A request on `a.b.c` sees objects of `a.b.c` and of its ancestors `a.b` and `a`. Ancestors are matched with the `ltree` operator on PostgreSQL and by path prefix in the file backend. `inherit=false` restricts a list to the addressed plan.

### 4.3 Endpoints

All under `/api/v1`:

| Method and path | Verb | Notes |
| --- | --- | --- |
| `GET /plans/{plan}/{type}/{id}` | get | Returns `ETag` = version |
| `GET /plans/{plan}/{type}` | list | `labelSelector`, `fieldSelector`, `limit` (max 500), `continue`, `watch=true` |
| `POST /plans/{plan}/{type}` | create | `Idempotency-Key` header supported |
| `PUT /plans/{plan}/{type}/{id}` | replace | Needs `If-Match` or `version` |
| `PATCH /plans/{plan}/{type}/{id}` | patch | JSON Merge Patch (RFC 7396) |
| `DELETE /plans/{plan}/{type}/{id}` | delete | `propagation`, `force` |
| `GET /watch?types=a,b` | watch | Across all plans |
| `GET /resources/{type}` | list | Across all plans; needs the `list` verb on the type |
| `GET /plans/{plan}/task/{id}/context` | | Task shortcut: predecessor outputs |
| `GET /openapi.json`, `/info`, `/whoami` | | Generated OpenAPI, server time zone, caller identity |

Errors are RFC 9457 problem documents with a stable `code` (`ErrorCode`): `not_found`, `already_exists`, `version_conflict`, `invalid`, `schema_violation`, `cycle`, `invalid_reference`, `admission_denied`, `unauthorized`, `forbidden`, `compacted`, `too_many_requests`, `internal`, and others. The CLI maps them to exit codes (see `cli/.../client/ExitCodes`).

### 4.4 Leases and expiry

A lease is a resource (`lease`, id = the task id) with an `expireTime` set by the server. The core treats an expired resource as absent: reads skip it, and a create on its key replaces it. `ExpiryReaper` deletes expired resources. So claims and heartbeats need no special code path. Only server time counts.

### 4.5 Shortcuts and MCP

Task shortcuts (`claim`, `close`, `next`, `context`, `update`) are compositions of generic verbs on the `task`, `comment` and `lease` types. `McpShortcuts` and `McpTools` expose the same operations to MCP clients (`/mcp`, Streamable HTTP) and the CLI exposes them through `taskplan mcp`.

---

## 5. Write path

A write is one transaction in the store. Admission runs before the transaction so a slow hook never holds a row lock; the store then re-checks the version.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client (CLI, UI, operator)
    participant F as Security filter
    participant R as ResourceController
    participant A as AdmissionChain
    participant S as ResourceStore
    participant W as WatchHub
    participant D as Audit / event log

    C->>F: PATCH /plans/p/task/42 (If-Match optional)
    F->>F: authenticate, RBAC verb check
    F->>R: request (plan, type, id)
    R->>R: merge patch on the latest body, id allocation if create
    R->>A: validate (JSON Schema, then validating hooks)
    A-->>R: allowed / admission_denied
    R->>S: commit(Mutation.Update, expectedVersion)
    S->>S: check version, bump revision, write resource
    S->>D: append event and audit record
    S-->>R: new Resource (version = revision)
    S-->>W: Event (ADDED / MODIFIED / DELETED)
    W-->>C: stream line to matching watchers
    R-->>C: 200 with ETag
```

Points to keep in mind:

- Writes go through `ResourceStore.commit(List<Mutation>)`. A list of mutations is applied atomically. `Mutation` is `Create`, `Update(expectedVersion)` or `Delete(expectedVersion)`.
- Merge patch without a precondition is retried internally when a concurrent write slips in, then returns 409 (`version_conflict`). Writers on disjoint fields do not conflict.
- The version of a resource is the revision of the commit that wrote it. Watchers resume from revisions.
- The DAG cycle check reads a server-side edge index updated on commit, not the eventually consistent ready cache.

---

## 6. Storage backends

The `ResourceStore` SPI (`core/ResourceStore`) has the operations get, list, commit, expired, audit, watch from a revision, compact, `currentRevision`, and day-id allocation. Both backends must pass `server-store-tck`.

```mermaid
flowchart LR
    SPI["ResourceStore<br/>get, list, commit,<br/>watch(fromRevision),<br/>compact, audit,<br/>nextDayId"]
    subgraph File["store/file (default, single instance)"]
        MEMIDX["in-memory maps<br/>ResourceIndex"]
        LOG["log/*.jsonl<br/>one line per write<br/>fsync + group commit"]
        SNAP["snapshot-R.json"]
        AUD["audit files"]
        LOCK["LOCK file<br/>single writer"]
    end
    subgraph PG["store/pg (several instances)"]
        RES[("resource table<br/>PK type, plan, id")]
        EVT[("event table<br/>revision PK")]
        AUDT[("audit table<br/>monthly partitions")]
        IDC[("id_counter")]
        NOTIFY["LISTEN / NOTIFY<br/>PgEventTailer"]
    end
    SPI --> File
    SPI --> PG
    LOG --> SNAP
    RES --- EVT
    EVT --> NOTIFY
```

| | File backend | PostgreSQL backend |
| --- | --- | --- |
| Instances | One (directory lock) | Many, stateless behind a load balancer |
| Revision order | Single writer, gap-free | Single-row revision counter, serialises commits |
| Durability | fsync per write, group commit | Database |
| Recovery | Load newest snapshot, replay log, truncate partial last line | Database |
| Migrations | none | Flyway (`db/migration`, Java migrations in `store/pg`) |
| Backup | `taskplan admin backup` (snapshot then copy) | Database tooling |

Changing a storage behaviour means changing both backends and the TCK. `FileResourceStoreBackupTest` checks backup under write load.

---

## 7. Watch

A watch is a list with `watch=true` (or `/watch`). Streams are NDJSON by default and SSE when the client asks for `text/event-stream`.

```mermaid
sequenceDiagram
    autonumber
    participant Cl as Watcher (CLI / UI)
    participant WC as WatchController
    participant WH as WatchHub
    participant S as ResourceStore

    Cl->>WC: GET /plans/p/task?watch=true&sinceVersion=R
    WC->>WH: subscribe(filter: type, plan ancestry, selector, RBAC)
    WH->>S: watch(fromRevision = R)
    alt R older than retention
        S-->>WC: compacted (410 Gone)
        WC-->>Cl: ERROR, client must list again
    else in window
        S-->>WH: buffered events after R
        WH-->>Cl: ADDED / MODIFIED / DELETED lines
        loop every heartbeat (15s)
            WH-->>Cl: BOOKMARK with current revision
        end
    end
    Note over WC,Cl: stream ends at timeout or overflow;<br/>client resumes from its last version
```

The informer (`client/informer/SharedInformer`) implements the client half: list, watch, remember the last revision, resume, and relist on 410. The UI uses SSE with `Last-Event-ID`.

Watchers have bounded buffers. A slow consumer is disconnected and resumes from its revision, so a watch never blocks a writer.

---

## 8. Admission

Admission runs in `AdmissionChain` on every write, after schema validation.

- **Built-in hooks** (`admission/builtin/`): holder check for leases and tasks, plan visibility of references, DAG cycle check.
- **Declared hooks**: `admission-hook` resources, registered per plan and verb. Each has a type of `expression` (CEL via `dev.cel:cel`, compiled once, cost-limited) or `webhook` (HTTP, timeout, circuit breaker).
- Validating hooks run in parallel, mutating hooks sequentially. Each hook has a `failurePolicy`.
- `taskplan.admission.hook` metrics record latency and outcome per hook.

The admission request exposes `object`, `oldObject` and `request` (`verb`, `user`, `plan`, `type`, `id`).

---

## 9. Security

```mermaid
flowchart LR
    REQ["HTTP request"] --> BT["BearerTokenFilter"]
    BT -->|"tp_... API key"| KEY["ApiKeys<br/>SHA-256(pepper || secret)"]
    BT -->|"signed JWT"| TS["TokenSigner<br/>ScopedTokens"]
    BT -->|"OIDC bearer"| OIDC["OidcAuthenticator"]
    KEY & TS & OIDC --> P["Principal"]
    P --> AZ["Authorizer<br/>PermissionTable"]
    AZ -->|"role and role-binding"| RB[("role, role-binding<br/>resources")]
    AZ --> OK["allowed verb on type"]
    AZ --> NO["403 forbidden"]
```

- **Principals**: humans through OIDC; machines through service accounts (`service-account` resources) with API keys (`api-key`, secret shown once, stored as a salted hash) or signed tokens. Operators and runners are service accounts too.
- **RBAC as data**: `role` (verbs on types) and `role-binding` (principal to role, global). `PermissionTable` is compiled from them and refreshed by an informer. Built-in roles (`admin`, `planner`, `agent`, `runner`, `scheduler`, `viewer`) are created at startup when missing and never overwritten.
- Security types (`role`, `role-binding`, `service-account`, `api-key`, `admission-hook`) require `manage-security` in addition to a verb, so a wildcard read grant does not expose them.
- Some rules are not field-level yet: "a runner patches only `task.status`" and "an agent patches only tasks it holds" are admission hooks (see section 12).
- A bootstrap admin token is created by `taskplan server --local`.

---

## 10. Built-in operators and the reconcile framework

Operators are controllers: they watch resources through an informer and write results back through the API. The built-in ones run in the server process but use `InProcessApiClient` with the same contract as external operators, so no operator reads tables directly.

```mermaid
flowchart TB
    subgraph Server
        ST["Shared task graph<br/>(TaskGraph, lease index)"]
        IN["SharedInformer<br/>(in-process)"]
        subgraph Ops["operators"]
            RDY["ReadyLabelOperator<br/>sets ready=true"]
            DAG["DagValidatorOperator<br/>labels dagError=dangling|cycle"]
            SCH["SchedulerOperator<br/>binds ready tasks to pools"]
            POOL["PoolOperator<br/>workspace pool state"]
            HEALTH["WorkspaceHealthOperator"]
            GC["GarbageCollector<br/>owner references"]
            WHD["Webhook dispatcher"]
        end
        CTRL["reconcile.Controller<br/>RateLimitedWorkQueue<br/>Reconciler, LeaderElection"]
    end
    API[("REST / watch API")]

    API --> IN --> CTRL --> Ops
    Ops -- "merge-patch / create" --> API
    ST --> RDY
    ST --> DAG
    LE[("lease operator.name<br/>in root plan")] -. leader election .- CTRL
```

The reconcile framework (`operators/reconcile`):

- `RateLimitedWorkQueue`: deduplicated keys, one in-flight reconcile per key, exponential requeue on error (5 ms doubling, capped at 1000 s), delayed requeue.
- `Reconciler.reconcile(key)`: level-based and idempotent; returns done, rate-limited or requeue-after.
- `LeaderElection`: one lease per operator (`operator.<name>`) in the root plan, renewed every TTL/3; only the leader's workers run.
- `Controller`: informers feed the queue through the keys their events map to. Metrics through `ControllerMetrics`.

The same model is in `operator-sdk/` for out-of-process operators. A new operator should be a `Reconciler` plus its key mapping, and should not touch the store.

---

## 11. CLI, client library, runner, and the operator SDK

### 11.1 Client library (`client/`)

Spring-free. Holds the generated `model/` records (do not edit by hand, see section 13), the `api/ApiClient` interface, the `http/` implementation (`HttpApiClient`, `HttpApiWatch`) and the `informer/SharedInformer`. Both the CLI and the SDK depend on it.

### 11.2 CLI (`cli/`)

Picocli commands in `cli/cmd/`, built as a GraalVM native image with a portable jar as fallback. Stdout carries JSON only; diagnostics go to stderr. Keep the code native-image friendly: no reflection beyond what picocli-codegen generates; prefer maps or registered records.

```mermaid
flowchart LR
    MAIN["Main / TaskplanCommand<br/>(picocli)"]
    subgraph cmd["cmd/"]
        TASK["create, show, list, update,<br/>claim, unclaim, next, close, context"]
        ADM["admin, server (--local),<br/>config, version"]
        IO["import, export, beads/linear/jira/github importers"]
        VCS["vcs, vcs-trailer, git files"]
        MCPC["mcp"]
        RUN["runner"]
    end
    CFG["config/ ClientConfig<br/>flags > env > config.yaml"]
    CLIENT["client/ ApiClient<br/>(org.taskplan.client)"]
    MAIN --> cmd
    cmd --> CFG
    cmd --> CLIENT
    MCPC --> BRIDGE["mcp/McpBridge<br/>stdio to /mcp"]
    RUN --> RUNNER
```

### 11.3 Runner (`cli/.../runner/`)

`taskplan runner --pool <id>` registers workspaces for a pool, heartbeats their leases, and runs tasks bound to them. Executors:

| Class | Executes |
| --- | --- |
| `ShellExecutor` | A shell command in the slot, own process group, timeout |
| `PromptExecutor` | A non-interactive agent CLI with a composed prompt (`PromptComposer`, `PromptConfig`) |
| `ContainerExecutor` | A container engine with the slot bind-mounted |

Workspace provisioning (`WorkspaceProvisioner`, `Provisioner`) uses one shared partial git repository per URL and one git worktree per slot, with sparse checkout. The measured recipe and its pitfalls are in PRD-technical.md ("Git spike"). `Sandbox` and `CleanupFinalizer` handle isolation and saving work before a slot is cleaned. `WorkspaceUsage` and `TaskRuns` keep the state reported to the server.

Workspace phases in the code (`Runner.java`): `provisioning`, `idle`, `cleaning`, `broken`, `draining`. The task-run lifecycle below follows the design in PRD-technical.md; check `TaskRuns.java` for the states actually written.

```mermaid
stateDiagram-v2
    [*] --> Bound: scheduler binds task to pool
    Bound --> Running: runner claims taskrun
    Running --> Succeeded: executor exits 0
    Running --> Failed: non-zero exit or timeout
    Running --> Cancelled: run canceled
    Succeeded --> Cleaning: read-write workspace
    Failed --> Cleaning
    Cancelled --> Cleaning
    Cleaning --> Idle: workspace clean, work saved
    Cleaning --> Broken: clean failed
    Idle --> Provisioning: next run
    Broken --> [*]: admin action
```

### 11.4 Operator SDK (`operator-sdk/`)

No Spring. Provides `RateLimitedWorkQueue`, `Reconciler`, `LeaderElector` and `Controller` (the same design as section 10). `examples/operator-hello` shows a complete operator: it registers the `greeting` type and labels each new greeting. Run it with `TASKPLAN_SERVER`, `TASKPLAN_PLAN` and `TASKPLAN_TOKEN`.

---

## 12. Known gaps between design and code

Read this before trusting `PRD-technical.md` for implementation details.

| Topic | Design document says | Code does |
| --- | --- | --- |
| Runner executors | `shell` in v1; `prompt`, `container` and read-only runs deferred (taskplan-7q2) | The runner runs only `shell`; the `container` and `prompt` executors exist as classes in `cli/.../runner/` but are not wired in |
| Field-level RBAC | `set-privileged-fields` and `bind` need enforcement (taskplan-iac.10, iac.11) | Not enforced yet |
| Runner and agent patch rules | Enforced by admission hooks | Partly; see the design's "Security" section |
| Runner `/metrics` endpoint | Planned | Not implemented |
| Watch lag metric, ready to bind latency | Planned | Not measured yet |
| Docker start (`taskplan server --local --docker`) | Planned | Not implemented; no image published |

If you resolve one of these, update the design document and this table in the same change.

---

## 13. Build, test, code generation

```sh
make build        # UI (if ui/ present), server jar, CLI; no tests
make test         # ./mvnw verify, plus UI unit tests
make lint         # spotless:check and compile with -Werror
make format       # palantir-java-format
make codegen      # regenerate api/openapi.json, client model/, ui/src/app/api/
make test-e2e     # CLI golden tests against a real server
```

Requirements: JDK 25 (`JAVA_HOME`), GNU make, Maven through `./mvnw`. Native CLI needs GraalVM for JDK 25 with `native-image`.

Code generation chain (OpenAPI is the contract):

```mermaid
flowchart LR
    SRV["server: built-in types<br/>+ OpenApiGenerator"] -->|"OpenApiSnapshotTest<br/>-Dtaskplan.openapi.update"| OAPI["api/openapi.json"]
    OAPI -->|"ModelsAreCurrentTest<br/>-Dtaskplan.codegen.update"| JM["client/.../model/*.java<br/>+ native reflection config"]
    OAPI -->|"npm run codegen"| TS["ui/src/app/api/<br/>models + ApiService"]
```

Generated files are never edited by hand. Stale generated files fail `./mvnw verify` (Java) and `npm test` (TypeScript). After changing a built-in type or the API, run `make codegen` and commit the result.

Test layers:

| Layer | Where | How |
| --- | --- | --- |
| Store contract | `server-store-tck/` | Same suite for file and PostgreSQL (Testcontainers) |
| Server | `server/src/test` | Spring context tests, backup, watch load |
| CLI | `cli/src/test` (`e2e` profile) | Golden JSON output and exit codes against a server jar |
| Operators | `operator-sdk`, `server` tests | Informer resume, leader election |
| UI unit | `ui/` | `npm test` |
| UI smoke | `ui/e2e/` | Playwright, mocked API, `npm run e2e`, not part of `make test` |

---

## 14. Deployment

```mermaid
flowchart TB
    subgraph Local["Local"]
        L1["taskplan server --local"] --> L2["one JVM<br/>file backend in ~/.local/share/taskplan<br/>127.0.0.1:8080"]
    end
    subgraph K8s["Kubernetes (deploy/helm/taskplan)"]
        ING["Ingress"] --> SVC["Service"]
        SVC --> SRV["server Deployment<br/>file backend: 1 replica + PVC<br/>postgresql: 2+ replicas"]
        SRV --> PGDB[("PostgreSQL")]
        SRV -. /actuator/prometheus .-> SM["ServiceMonitor"]
        RSS["runner StatefulSet<br/>one per pool<br/>PVC: mirrors and slots"] -->|"HTTPS API + watch"| SVC
    end
```

The chart's templates: `server-deployment.yaml`, `server-pvc.yaml`, `server-service.yaml`, `server-secret.yaml`, `runner-statefulset.yaml`, `ingress.yaml`, `servicemonitor.yaml`. Check `deploy/helm/README.md` for values.

---

## 15. Conventions

- Java 25; base package `org.taskplan`; Jackson 3 (`tools.jackson.*`) everywhere.
- `-Xlint:all -Werror`; formatting by Spotless (palantir-java-format). Run `make format` before committing.
- The CLI writes only JSON to stdout.
- Business logic stays in the generic core or in operators. Do not add task-specific endpoints to the server; add a type or a shortcut.
- Operators use the public API, never the store.
- Versions are centralised in the root `pom.xml`.
- Do not hand-edit generated code; change the source and run `make codegen`.
- Issues are tracked with beads (`bd`); see `AGENTS.md`.
