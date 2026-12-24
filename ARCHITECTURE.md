# taskplan architecture

taskplan is a task DAG tracker for AI agents and the humans who supervise them. It is designed like Kubernetes: a small, generic API server stores flat JSON resources, and everything task-specific (tasks, comments, claims, readiness, scheduling, execution) is built on top of that core as resource types, admission hooks and operators.

This document explains the concepts and how the parts fit together. The normative specifications are [PRD.md](PRD.md) (product behaviour) and [PRD-technical.md](PRD-technical.md) (implementation choices). Where this document and those files disagree, the PRDs win.

## Contents

1. [Big picture](#1-big-picture)
2. [Repository modules](#2-repository-modules)
3. [Core concepts](#3-core-concepts)
4. [Data model](#4-data-model)
5. [API server internals](#5-api-server-internals)
6. [Write path and admission](#6-write-path-and-admission)
7. [Watch and informers](#7-watch-and-informers)
8. [Claims, leases and readiness](#8-claims-leases-and-readiness)
9. [Operators](#9-operators)
10. [Scheduling and runners](#10-scheduling-and-runners)
11. [Workspaces and executors](#11-workspaces-and-executors)
12. [Storage backends](#12-storage-backends)
13. [Security model](#13-security-model)
14. [Interfaces: CLI, MCP, web UI](#14-interfaces-cli-mcp-web-ui)
15. [Deployment, observability and build](#15-deployment-observability-and-build)
16. [Glossary](#16-glossary)

---

## 1. Big picture

A single server process owns all state and all logic. Clients are thin: the `taskplan` executable (CLI and runner), the web UI, MCP clients and external operators each talk to the same public REST/JSON API. Nothing else reads or writes the store.

```mermaid
flowchart LR
    subgraph Clients
        AG["AI agents<br/>(shell via taskplan CLI)"]
        MC["MCP clients<br/>(agents, IDEs)"]
        HU["Humans<br/>(web browser)"]
        RN["taskplan runner<br/>(on workspace hosts)"]
        EO["External operators<br/>(Java SDK or any language)"]
    end

    subgraph Server["taskplan server (Spring Boot, one JVM)"]
        API["REST API /api/v1<br/>generic verbs + watch"]
        MCPS["MCP endpoint /mcp"]
        UI["Static web UI /"]
        ADM["Admission chain<br/>validation and hooks"]
        AUTH["Authentication<br/>and RBAC"]
        CORE["Resource core<br/>generic store, ids, watch"]
        OPS["Built-in operators<br/>ready, DAG, scheduler,<br/>pool, GC, webhooks, health"]
        STORE[("Storage SPI<br/>file backend, PostgreSQL later")]
    end

    AG --> API
    MC --> MCPS
    HU --> UI
    HU --> API
    RN --> API
    EO --> API
    MCPS --> API
    API --> AUTH --> ADM --> CORE --> STORE
    CORE -. "watch events" .-> OPS
    OPS -- "API client, in process" --> API
    CORE -. "watch events" .-> RN
    CORE -. "watch events" .-> EO
```

Two rules shape everything else:

- **The server owns the logic.** DAG integrity, readiness, leases, permissions and the audit log live on the server. A client never computes ids, never trusts its own clock for leases and never keeps a local database.
- **The core is generic.** The core knows resources, versions, labels, selectors, watch, owner references and finalizers. It has no task-specific endpoints. The `task` shortcuts (`create`, `claim`, `close`, `next`, ...) are compositions of generic verbs on the `task`, `comment` and `lease` types.

---

## 2. Repository modules

```mermaid
flowchart TD
    CLI["cli/<br/>taskplan command<br/>picocli, no Spring<br/>GraalVM native image"]
    CLIENT["client/<br/>Spring-free shared code<br/>JSON, API models, HTTP, informer"]
    SDK["operator-sdk/<br/>work queue, reconciler,<br/>leader elector, controller"]
    SERVER["server/<br/>Spring Boot 4, JDK 25<br/>virtual threads, MVC"]
    UI["ui/<br/>Angular SPA<br/>AG Grid, ECharts, dagre"]
    API["api/openapi.json<br/>contract snapshot"]
    EX["examples/operator-hello"]
    TCK["server-store-tck/<br/>storage SPI contract tests"]
    HELM["deploy/helm/<br/>Kubernetes chart"]

    CLI --> CLIENT
    SDK --> CLIENT
    EX --> SDK
    SERVER -. "in-process operators use<br/>the same informer contract" .-> CLIENT
    API -- "generates" --> CLIENT
    API -- "generates" --> UI
    SERVER -- "serves built UI" --> UI
    TCK -. "tests every store backend" .-> SERVER
    HELM -. "deploys" .-> SERVER
    HELM -. "deploys runners from" .-> CLI
```

| Module | Package | Role |
| --- | --- | --- |
| `server/` | `org.taskplan.server` | API server, resource core, admission, security, storage backends, built-in operators, MCP endpoint, metrics |
| `cli/` | `org.taskplan.cli` | The single `taskplan` executable: CLI commands, the runner, the MCP stdio bridge, importers (Beads, GitHub, Jira, Linear) |
| `client/` | `org.taskplan.client` | JSON mapping, generated API models, HTTP client, shared informer. Shared by CLI, runner and operators |
| `operator-sdk/` | `org.taskplan.operator` | Out-of-process operator framework (queue, reconciler, leader election, controller) without Spring |
| `ui/` | (Angular) | Human web interface, calls only the public API and the watch stream |
| `api/` | | Committed OpenAPI snapshot; the contract that client code and the UI are generated from |
| `server-store-tck/` | `org.taskplan.server.store.tck` | Contract test suite that every storage backend must pass |
| `deploy/helm/` | | Helm chart for server, runners and ingress |

Code generation flows one way: the server produces `api/openapi.json`, which generates the Java models in `client/` and the TypeScript models and `ApiService` in `ui/`. Generated files are never edited by hand; tests fail when they are stale.

---

## 3. Core concepts

### 3.1 Resource

A resource is a flat JSON document identified by three things: its **type**, its **plan** and its **id**. It has a **system envelope**, which the server sets, and a **body**, which is type-specific.

```mermaid
classDiagram
    class Resource {
        +string type
        +string plan
        +string id
        +long version
        +instant createdTime
        +instant updatedTime
        +string createdBy
        +string updatedBy
        +map labels
        +instant expireTime
        +list ownerReferences
        +list finalizers
        +instant deletionTime
        +object body
    }
    class TypeDefinition {
        +string name
        +string idStrategy
        +string scope
        +jsonSchema schema
        +list indexedFields
        +list textFields
        +list printerColumns
        +map references
    }
    Resource --> TypeDefinition : "type names"
```

- **System fields** (`type`, `plan`, `id`, `version`, timestamps, `createdBy`, `updatedBy`, `labels`, `expireTime`, `ownerReferences`, `finalizers`, `deletionTime`) are set by the server. Clients cannot write them directly.
- **Body** is validated only against the JSON Schema declared by the type. The core never interprets body semantics.
- **Version** is the global, monotonic revision of the last write to the resource. It is the optimistic-concurrency token (`ETag`).

### 3.2 Type

A type is a resource kind (`task`, `comment`, `lease`, `workspace`, ...). Types are themselves resources: a `type` resource in the root plan registers a new kind, with its schema, id strategy, indexed fields and printer columns. This is the CRD analogue. The built-in types are declared in `server/src/main/resources/types/*.json` and registered at startup. Adding a type therefore needs no server code and produces a new REST path, OpenAPI schema, MCP tools and a UI grid automatically.

### 3.3 Plan

A plan is a node in a hierarchy of containers written as a dotted path (`acme`, `acme.web`, `acme.web.api`). A plan scopes **visibility and references**, not permissions:

```mermaid
flowchart TD
    ROOT["root plan<br/>types, roles, role-bindings,<br/>admission-hooks, workspace-pools"]
    ACME["acme"]
    WEB["acme.web"]
    API["acme.web.api"]
    OPS["acme.ops"]
    ROOT --> ACME
    ACME --> WEB
    WEB --> API
    ACME --> OPS

    API -. "sees resources of its plan<br/>and of its ancestors:<br/>acme.web, acme, root" .-> WEB
```

- A resource in plan `P` can reference (`parent`, `blockedBy`, owner) only resources in `P` or an ancestor of `P`.
- A list in plan `P` returns objects of `P` and its ancestors (`inherit=true`, the default). `subtree=true` lists the plan and its sub-plans instead.
- Global, server-wide objects (roles, role bindings, service accounts, API keys, admission hooks, types) live in the root plan.

### 3.4 Labels and selectors

Labels are free-form key/value tags on every resource. Selectors use Kubernetes syntax (`ready=true,pool in (a,b),!blocked`). The server maintains a few labels itself, for example `ready=true` (computed by the ready operator). Field selectors (`status in (started,unstarted),priority<=2`) work on system fields and on the type's declared `indexedFields`; a non-indexed path is refused with 400, never scanned silently.

### 3.5 Ids

Task ids are **day ids**: `yyyy-mm-dd:N`, where `N` comes from one server-wide counter that restarts each day. The server computes the day in its configured timezone, so clients never compute ids. The CLI accepts **short ids** (`:N`, `d-1:N`, `05:N`) and expands them using `GET /api/v1/info`, which exposes the server's `timezone` and `today`. The API itself accepts only canonical ids.

### 3.6 Concurrency: versions, merge-patch and idempotency

- **Replace and compare-and-set** writes carry `If-Match` (or `version` in the body). A mismatch returns 409 `version_conflict`.
- **Merge-patch** (RFC 7396) without a precondition is applied atomically to the latest version. Writers on disjoint fields never conflict.
- **Create** with an `Idempotency-Key` returns the first result when retried, so an agent retrying after a network failure does not create a duplicate task.
- Errors use RFC 9457 Problem Details with a stable `code` (`not_found`, `version_conflict`, `busy`, `cycle`, `compacted`, ...). The CLI maps those to exit codes.

### 3.7 Watch and events

Every committed write produces an event (`ADDED`, `MODIFIED`, `DELETED`) with a revision. Clients list once and then watch from that revision, so no change is missed. Details are in [section 7](#7-watch-and-informers).

### 3.8 Owner references, finalizers and garbage collection

Deleting an object removes what it owns through two generic mechanisms, not through type-specific code in the core:

- `ownerReferences`: a dependent names its owners. When all owners are gone, the built-in garbage collector deletes the dependent through the normal delete path. A task owns its `comment`s, `lease`s and `taskrun`s; a `taskrun` owns its `artifact`s.
- `finalizers`: an object with finalizers is not removed on delete. It gets a `deletionTime`, stays visible, and each owning operator removes its own finalizer after cleanup. The runner uses `runner.taskplan/cleanup` so that a deleted workspace is cleaned before it disappears.

---

## 4. Data model

### 4.1 Built-in types

| Type | Scope | Purpose |
| --- | --- | --- |
| `plan` | tree | Containers and their hierarchy; plan deletion with cascade |
| `type` | root | Registered resource kinds (the CRD analogue) |
| `task` | plan | The work item: title, spec, status, parent, blockers, outputs, scheduling fields |
| `comment` | plan | Notes on a task, editable only by their author |
| `lease` | plan | A claim: holder, `ttl`, `expireTime`. Id = task id for claims, or `operator.<name>` for leader election |
| `taskrun` | plan | One execution attempt of a task by a runner: phase, executor, timing, tokens, cost |
| `workspace` | plan | A prepared checkout on a host, reused across tasks |
| `workspace-pool` | root | A group of workspaces with a selector, a mode (`push` or `pull`), limits and a run timeout |
| `artifact` | plan | Output of a taskrun: inline content up to 256 KiB, larger content as chunked blobs |
| `admission-hook` | root | Validating or mutating rule: a CEL expression or a webhook |
| `role`, `role-binding` | root | RBAC: verbs on types, granted to principals |
| `service-account`, `api-key` | root | Non-human identities and their hashed secrets |
| `webhook-subscription` | root | Outbound notifications on events |
| `view` | plan | Saved query (registered by the admin, not built in) |

### 4.2 Relations

```mermaid
erDiagram
    PLAN ||--o{ TASK : "contains"
    TASK ||--o{ TASK : "parent / blockedBy / relatedTo"
    TASK ||--o{ COMMENT : "owns"
    TASK ||--o| LEASE : "claimed by (lease id = task id)"
    TASK ||--o{ TASKRUN : "owns"
    TASKRUN ||--o{ ARTIFACT : "owns"
    TASK }o--o| WORKSPACE : "bound to (task.workspace)"
    TASKRUN }o--|| WORKSPACE : "runs in"
    WORKSPACE ||--o| LEASE : "usage lease (resourceType workspace)"
    WORKSPACE_POOL ||--o{ WORKSPACE : "groups"
    SERVICE_ACCOUNT ||--o{ API_KEY : "has"
    ROLE_BINDING }o--|| ROLE : "roleRef"
    ROLE_BINDING }o--o{ SERVICE_ACCOUNT : "subjects"
```

### 4.3 Task lifecycle

Every task `status` is one of five fixed categories. Blocked is derived from open blockers and is never stored.

```mermaid
stateDiagram-v2
    [*] --> backlog
    backlog --> unstarted: triaged
    unstarted --> started: claim (lease created)
    started --> unstarted: unclaim / failed run
    started --> completed: close, done
    unstarted --> completed: close, done
    unstarted --> canceled: close, wontdo or duplicate
    started --> canceled: close
    completed --> [*]
    canceled --> [*]
```

A task is **ready** when its status is open (`backlog`, `unstarted` or `started`), all its `blockedBy` tasks are `completed`, and it has no live lease. The ready operator writes the `ready=true` label.

### 4.4 Taskrun and workspace phases

```mermaid
stateDiagram-v2
    state "taskrun" as TR {
        [*] --> pending
        pending --> running
        running --> succeeded
        running --> failed: exit, timeout, stuck, error
        running --> canceled
        pending --> canceled
    }
    state "workspace" as WS {
        [*] --> provisioning
        provisioning --> idle
        provisioning --> broken: provisioning failed
        idle --> busy: taskrun admitted
        busy --> cleaning: read-write run ends
        cleaning --> idle: work saved, slot reset
        cleaning --> broken: tree cannot be restored
        idle --> draining: runner shutdown
        draining --> [*]
    }
```

---

## 5. API server internals

The server is a Spring Boot 4 application on JDK 25 with Spring MVC running on **virtual threads**. Each watch holds one virtual thread, so long-lived streams are cheap without a reactive stack.

```mermaid
flowchart TB
    subgraph HTTP["HTTP layer"]
        F1["Request size and rate limit filters"]
        F2["Bearer token and OIDC filters"]
        F3["Write context filter<br/>(actor, impersonation, trace)"]
        RC["ResourceController<br/>/api/v1/plans/{plan}/{type}[/{id}]"]
        WC["WatchController<br/>/api/v1/watch, ?watch=true"]
        SC["Shortcut controllers<br/>task context, graph, plan, info"]
        MC["McpController<br/>/mcp"]
        AC["AdminController, AuditController,<br/>TokenController, OidcController"]
        OA["OpenApiController<br/>generated at runtime"]
    end

    subgraph Core["Resource core (org.taskplan.server.core)"]
        RRS["ResourceReadService"]
        RWS["ResourceWriteService"]
        LQ["ListQuery, Selectors, TextSearch,<br/>aggregation"]
        TC["TypeCatalog<br/>registered types"]
        MP["MergePatch, JsonDiff"]
        ID["IdGenerator, IdempotencyCache"]
        ER["ExpiryReaper"]
    end

    subgraph Pluggable["Pluggable"]
        AD["AdmissionChain<br/>(admission package)"]
        RS["ResourceStore SPI"]
        WH["Watch history / event log"]
    end

    F1 --> F2 --> F3
    F3 --> RC & WC & SC & MC & AC
    RC --> RRS & RWS
    WC --> WH
    MC --> RC
    RWS --> AD
    RWS --> ID
    RWS --> RS
    RRS --> LQ --> RS
    RWS --> TC
    RRS --> TC
    ER --> RS
    RS --> WH
    OA --> TC
```

Notable packages:

| Package | Contents |
| --- | --- |
| `api` | Controllers, problem-detail mapping, request actor, ownership and query rules |
| `core` | Resource model, store SPI, error codes, selectors, paging, merge-patch, id generation, expiry reaper |
| `admission` | Admission chain, built-in hooks, CEL expression hooks, webhook client, circuit breaker |
| `security` | Authentication (bearer, OIDC, API keys, scoped tokens), `Authorizer`, permission table, built-in roles |
| `store.file`, `store.memory`, `store.pg` | Storage backends behind the same SPI |
| `operators` | Built-in operators and the reconcile framework |
| `watch`, `ratelimit`, `metrics`, `openapi`, `mcp`, `logging` | Supporting services |

**Generic handler.** One controller serves every type: `GET|POST /plans/{plan}/{type}`, `GET|PUT|PATCH|DELETE /plans/{plan}/{type}/{id}`. Built-in shortcuts (`/plans/{plan}/task/{id}/context`, `/graph`, `/info`) are thin aliases or read models. Adding a type never adds controller code.

**OpenAPI and MCP are generated from the same operation list.** `GET /api/v1/openapi.json` is regenerated whenever a type is registered or changed. MCP tools are derived from the same operations, so REST and MCP cannot drift.

---

## 6. Write path and admission

A write goes through authentication, admission, a single store transaction and then the event stream.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant API as ResourceController
    participant AUTH as Authorizer
    participant ADM as Admission chain
    participant WS as ResourceWriteService
    participant ST as Store
    participant EV as Event log / watch

    C->>API: PATCH /plans/acme.web/task/2026-12-23:7 (If-Match: 12)
    API->>AUTH: authenticate token, check verb "patch" on "task"
    AUTH-->>API: allowed (principal = agent:alpha)
    API->>WS: merge-patch request
    WS->>ST: read latest version (no lock yet)
    WS->>WS: apply merge-patch, check version = If-Match
    WS->>ADM: validate (JSON Schema, hooks, holder check, dag-cycle-check)
    ADM-->>WS: allowed, or rejected with hook name
    WS->>ST: write (compare-and-set on version)
    ST->>ST: assign new revision, store resource, append audit record
    ST-->>EV: event MODIFIED with revision
    WS-->>API: 200 with new object and ETag
    API-->>C: 200
```

Key points:

- **Admission is synchronous and runs first.** Built-in checks (`task-holder-check`, `dag-cycle-check`, `task-field-limit`, `privileged-fields`, `binding-owner`, `task-output-required`, and others) and expression or webhook hooks can reject a write with a named `hook` in the error.
- **Webhooks run before the transaction opens**, so slow hooks never hold row locks. The write then re-checks `version`; a concurrent write yields 409 and the client retries.
- **Expression hooks use CEL** with a cost limit. In v1 they can only validate; mutation is deferred.
- **Cycle checks use a server-side edge index** that is updated synchronously on commit, not the eventually consistent ready cache.
- **Every write is audited**: actor, impersonation (`Taskplan-As`), verb, resource key and diff.

---

## 7. Watch and informers

Clients keep a local cache of resources without polling. The contract is: list once, watch from the list revision, resume after disconnects, relist only when the server says so.

```mermaid
sequenceDiagram
    autonumber
    participant I as Informer (client)
    participant S as Server
    participant L as Event log

    I->>S: GET /plans/acme/task (list)
    S-->>I: items + version R
    I->>S: GET /plans/acme/task?watch=true&sinceVersion=R
    S-->>I: BOOKMARK R (stream opens)
    loop each committed write
        L-->>S: event rev R+k
        S-->>I: {"event":"MODIFIED","version":R+k,"object":{...}}
    end
    Note over S,I: heartbeat every 15 s:<br/>BOOKMARK with current revision
    S--xI: connection drops
    I->>S: watch from last revision (Last-Event-ID or sinceVersion)
    alt revision still in buffer or event table
        S-->>I: replays missed events
    else revision compacted (410 Gone)
        S-->>I: ERROR compacted
        I->>S: relist, then watch again
    end
```

- **Transport:** NDJSON over chunked HTTP for the CLI and operators; SSE for the browser (native `EventSource`, resume by `Last-Event-ID`).
- **Filtering** happens per watch: type, plan ancestry, label and field selectors, and RBAC. The transitions when an object enters or leaves a selector's match are defined in PRD.md ("Watch semantics").
- **Slow consumers** have a bounded buffer. On overflow the server closes the stream and the client resumes.
- **Streams end** at `timeoutSeconds` (at most 1 hour). The client resumes from its last `version`.

On the client side, `client/.../informer/SharedInformer` implements this cycle. Built-in operators use the same informer through an in-process client (`InProcessApiClient`), so they go through the public API contract and keep no direct storage access.

---

## 8. Claims, leases and readiness

### 8.1 Leases

A lease is a resource whose `expireTime` is set by the server from `ttl` (default 30 minutes, max 24 hours). An **expired lease counts as absent**: reads skip it and a create on the same key replaces it. A core reaper deletes expired resources, so no operator is needed for expiry.

Leases serve three purposes:

| Use | Lease id | Holder |
| --- | --- | --- |
| Task claim | task id | the agent or runner principal |
| Workspace usage | workspace id (`resourceType: workspace`) | the runner |
| Leader election for an operator | `operator.<name>` in the root plan | the operator replica |

Only server time counts. Client clocks are never trusted.

### 8.2 Claim sequence

```mermaid
sequenceDiagram
    autonumber
    participant A as Agent (taskplan CLI)
    participant S as Server
    participant R as Ready operator

    A->>S: GET /plans/acme/task?labelSelector=ready=true
    S-->>A: candidates (shuffled by the client)
    loop each candidate
        A->>S: POST /plans/acme/lease {id: task, ttl: PT30M}
        alt lease created (201)
            S->>S: re-check readiness on create
            S-->>A: lease holder = agent:alpha
            A->>S: PATCH task status started (If-Match)
        else already held (409)
            S-->>A: 409 conflict, try next candidate
        end
    end
    Note over S,R: lease create triggers the ready operator,<br/>which removes ready=true from the task
    A->>S: PATCH task status completed, outputs
    A->>S: DELETE lease/task
    S-->>R: lease DELETED, recompute dependants
```

`next --claim` is a client loop over these calls, not a server endpoint. Its exit codes tell the agent what happened: 2 means nothing is ready, 3 means a conflict to retry, 4 means an unknown task.

### 8.3 Readiness

The **ready operator** keeps an in-memory DAG built from the task cache. When a task changes it recomputes only that task's dependants. When a lease appears, changes or expires, it recomputes that task. It then writes `ready=true` or removes it with a merge-patch.

---

## 9. Operators

An operator is a reconcile loop: it watches resources, queues keys, and makes actual state match desired state through the public API. Reconciliation is idempotent and level-based, so duplicate or missed events are harmless.

```mermaid
flowchart LR
    subgraph Inproc["Built-in operators (in server process)"]
        RDY["ready<br/>ready=true label"]
        DAG["dag<br/>dangling refs, cycle backstop<br/>dagError label"]
        SCH["scheduler<br/>binds ready tasks"]
        POOL["pool<br/>scales workspaces"]
        HLTH["health<br/>workspace heartbeat"]
        GC["gc<br/>owner refs, finalizers"]
        WHD["webhook<br/>event delivery"]
    end
    subgraph Fw["Reconcile framework (server operators/reconcile)"]
        INF["informer"]
        Q["RateLimitedWorkQueue<br/>dedup, one in flight per key,<br/>exponential requeue"]
        REC["Reconciler<br/>done / rateLimited / requeueAfter"]
        LE["LeaderElection<br/>lease operator.name"]
    end
    API["Public API"]

    API -- "watch events" --> INF --> Q --> REC
    REC -- "merge-patch via in-process client" --> API
    LE -. "only the leader runs workers" .-> Q
    RDY & DAG & SCH & POOL & HLTH & GC & WHD --> Fw
```

| Operator | Responsibility |
| --- | --- |
| `ready` | Maintains the `ready=true` label from blockers, status and leases |
| `dag` | Detects dangling `parent` or `blockedBy` references after deletes, and cycles as a backstop; sets the `dagError` label to `dangling` or `cycle` |
| `scheduler` | Binds ready runner tasks to idle workspaces by setting `task.workspace` (section 10) |
| `pool` | Scales workspace pools between `min` and `max`, using pending demand and idle timeouts |
| `health` | Marks a workspace `broken` when its runner is lost (its lease expired) and fails the taskruns left on it |
| `gc` | Garbage collection of owner references, finalizers and cascading deletes |
| `webhook` | Delivers events to webhook subscriptions in version order, at least once, retrying until the subscriber answers |
| `client` | `ApiClient` and `SharedInformer`, the in-process client used by all of the above |

**External operators** are separate processes (any language) that talk to the same API. The Java SDK in `operator-sdk/` provides `SharedInformer`, `RateLimitedWorkQueue` (5 ms doubling backoff, capped at 1000 s), `Reconciler`, `LeaderElector` and `Controller`. In-process third-party JVM plugins are deliberately not supported in v1.

---

## 10. Scheduling and runners

Runner tasks (tasks with a `workspaceSelector`) are placed by the scheduler, in the spirit of kube-scheduler setting `pod.spec.nodeName`.

```mermaid
sequenceDiagram
    autonumber
    participant U as Planner (human or agent)
    participant S as Server
    participant SCH as Scheduler operator
    participant RN as Runner (workspace host)
    participant EX as Executor (shell)

    U->>S: create task (workspaceSelector, shellCommand, ready=true)
    S-->>SCH: task ready and unbound
    SCH->>SCH: filter idle workspaces (labels, usage, sparsePaths)
    SCH->>S: patch task.workspace = ws-3 (If-Match)
    S-->>RN: task bound to my workspace
    RN->>S: claim lease on task (runner principal)
    RN->>S: admit usage on workspace (If-Match)
    RN->>S: create taskrun (pending, then running)
    RN->>EX: launch in the workspace
    loop while running
        RN->>S: renew lease every TTL/3
        RN->>S: stream output into artifact
    end
    EX-->>RN: exit code
    RN->>S: taskrun succeeded or failed, outputs
    RN->>S: task completed, or unbound and unstarted
    RN->>S: release lease and usage, workspace cleaning then idle
    S-->>SCH: workspace idle, task completed, dependants ready
```

**Scheduling cycle:** watch ready runner tasks in priority and age order; filter workspaces (phase `idle`, usage free for the requested access, labels match the selector, sparse checkout covers the task's `paths`); score (warm cache of the same repository and ref, affinity with the parent's last workspace, least loaded); bind with compare-and-set. No candidate means the task waits.

**Retries and stuck runs:**

- The number of attempts is the count of the task's failed taskruns. After `maxAttempts` the scheduler stops binding and labels `schedule=exhausted`.
- After a failure the task is unbound and waits for `min(1 min × 2^(attempts−1), 1 h)` after the failed run's end.
- A taskrun whose runner lease expired is marked `failed` with `reason: stuck`.
- The runner enforces `timeout` (task value, else the pool's `runTimeout`).

**Actors and modes.** A **push** pool is driven by the scheduler; its runners run only tasks bound to them. A **pull** pool is driven by agents calling `next --claim`, and the scheduler ignores it. Modes are set per pool. Self-driven agents, pull runners and push runners hold leases under their own principals.

The **runner** is the same `taskplan` binary in runner mode (`taskplan runner --pool <name> --slots 4 --root <dir>`). It keeps one bare partial git repository per URL and one git worktree per slot, so workspaces share objects and provision in seconds.

---

## 11. Workspaces and executors

A **workspace** is a slot on a host: a git worktree with a sparse checkout, with submodules configured for its pool. Provisioning is expensive; reuse is the point. A slot is reset between tasks, not re-created.

```mermaid
flowchart TD
    subgraph Host["Workspace host, runner root"]
        MIR["mirrors/&lt;hash of URL&gt;<br/>shared bare partial repository"]
        SUB["submodule mirrors<br/>(--reference)"]
        S1["slots/1<br/>worktree, sparse checkout"]
        S2["slots/2<br/>worktree"]
        LOG["logs/slot-n.log"]
        KEPT["kept/<br/>work that could not be pushed"]
    end
    ORIGIN[("Git remote origin")]
    ORIGIN -- "blob:none fetch" --> MIR
    MIR -- "git worktree" --> S1
    MIR -- "git worktree" --> S2
    MIR --- SUB
```

Lifecycle of a read-write run:

1. **Provision** (`provisioning` → `idle`): create the worktree without checkout, set the sparse cone, check out `origin/<baseRef>`, initialise submodules, run `setupCommands`. Failure makes the workspace `broken` with the failed step in `message`.
2. **Run** (`busy`): the executor works in the slot.
3. **Clean** (`cleaning`): save what differs from the recorded base commit, either by pushing a `taskplan/<task-id>` branch or as a `diff` artifact; then reset the slot to `origin/<baseRef>` and increment `reuseCount`. Work that cannot be saved stays in `kept/`. Like the run logs in `runs/`, it is deleted after the runner's `--retention` (default 30 days, `0` keeps it).
4. **Reprovision** when the pool's repository, sparse paths or submodules change, when `reuseCount` reaches `maxReuses`, or after a `broken` state.

**Executors** run the task in the slot. v1 launches only `shell`, always read-write; `prompt`, `container` and read-only runs are deferred (PRD.md, Executors in v1):

| Executor | What it runs | Notes |
| --- | --- | --- |
| `shell` | `bash -lc` of `shellCommand` | Privileged field (not `spec`), own process group, killed on cancel or timeout |
| `prompt` | Non-interactive agent CLI (e.g. `claude -p`) | Prompt = `preprompt` + `spec` + output of `contextCommands`, each wrapped in `<task-data>` delimiters |
| `container` | Docker or Podman | Slot bind-mounted (read-only for read-only runs), network policy per pool |

Read-only runs (`access: readOnly`) are the same kind of run with no write intent: the container executor mounts the slot read-only, and the run timeout applies to every executor, read-only included.

---

## 12. Storage backends

Storage is behind a small SPI: get, list, put-if-version, delete and watch-from-revision. Both backends must pass the same contract suite in `server-store-tck/`.

```mermaid
flowchart LR
    CORE["Resource core"] --> SPI{{"ResourceStore SPI"}}
    SPI --> FILE["File backend (v1)<br/>in-memory state + append-only log<br/>+ snapshots + audit files"]
    SPI --> PG["PostgreSQL backend (later)<br/>resource, event, audit tables<br/>ltree plans, jsonb, GIN indexes"]
    SPI --> MEM["In-memory (tests)"]
```

### 12.1 File backend (v1, single instance)

```mermaid
flowchart TD
    W["Write"] --> GC2["Group commit<br/>batch writes into one fsync"]
    GC2 --> LOG2["log/00000001.jsonl<br/>one line per write = one event<br/>revision = position in log"]
    W --> MEMS["In-memory state<br/>maps by key, label, plan, blockedBy"]
    LOG2 -. "every N writes" .-> SNAP["snapshot-REV.json"]
    LOG2 -. "retention" .-> DEL["old segments deleted,<br/>watch gets 410 Gone"]
    SNAP --> START["Startup: load newest snapshot,<br/>replay later log lines,<br/>truncate partial last line"]
    LOG2 --> START
```

- **Strict revision order for free**, because there is a single writer.
- **Backup is a copy**: `taskplan admin backup` forces a snapshot via the API, then copies the snapshot and the log segments while the server keeps running.
- **Limit:** the dataset must fit in memory, and the server is a single instance on local SSD.

### 12.2 PostgreSQL backend (later milestone)

- One generic `resource` table keyed by (`type`, `plan`, `id`), with `plan` as `ltree` and `labels` and `body` as `jsonb`.
- An `event` table written in the same transaction as the resource, notified with `LISTEN`/`NOTIFY`. Event tailers read from it.
- A single-row revision counter gives commit-ordered revisions.
- Expression indexes are created when a type declares indexed fields; a generated `tsvector` backs full-text search.

---

## 13. Security model

### 13.1 Identities

| Identity | How it authenticates | Typical use |
| --- | --- | --- |
| Human | OIDC (authorization code with PKCE) for the UI and API | Planners, admins |
| Service account | Bearer token (`tp_...` API key, or a signed JWT) | One agent, one runner, one external operator |
| Bootstrap admin | Bootstrap admin principal (`user:admin`), bound to the `admin` role by the `bootstrap-admin` binding | Setup and break-glass |
| Scoped token | Token narrowed by a `TokenScope`: its rules and constraints pin it to a plan, a task or a pool | Limited delegation |

API keys are stored as salted SHA-256 hashes with a server pepper and compared in constant time. An API key may carry a subset of its service account's roles; its effective rights are the intersection.

### 13.2 Authorization

```mermaid
flowchart LR
    REQ["Request<br/>principal + verb + type + plan"] --> AUTHZ["Authorizer"]
    PT[("PermissionTable<br/>compiled from role-binding and role<br/>refreshed by informer")] --> AUTHZ
    AUTHZ -->|allowed| ADMIT["Admission chain<br/>(field-level checks)"]
    AUTHZ -->|denied| F403["403 forbidden"]
    WATCH["Watch events"] --> FILT["Filtered per principal"]
    AUTHZ -. "same table" .-> FILT
```

- **Roles** are verbs on types: `READ` (get, list, watch) and `WRITE` (create, update, patch, delete), plus special verbs such as `bind`, `impersonate`, `manage-security` and `set-privileged-fields`.
- **Role bindings** map principals to roles, server-wide. They are never per plan.
- **Built-in roles** are `admin`, `planner`, `agent`, `runner`, `scheduler` and `viewer`. They are created when missing and never overwritten by a restart.
- **Security types** (`role`, `role-binding`, `service-account`, `api-key`, `admission-hook`) need `manage-security` even for a wildcard read.
- **Field-level limits** are enforced by admission hooks: an `agent` patch is limited to tasks it holds, and a `runner` patch to status, outputs and workspace release.

### 13.3 Privileged fields

`shellCommand`, `contextCommands` and `preprompt` can run code or change an agent's instructions. Only principals with the `set-privileged-fields` permission may set them. `shellCommand` runs on the runner host as the runner's user; context commands (deferred in v1) run inside the slot sandbox, never as root on the host. Runner tokens can only write taskruns, leases and workspaces of their own pool. Secrets are never stored in task bodies.

---

## 14. Interfaces: CLI, MCP, web UI

### 14.1 CLI

The `taskplan` executable is the only shell client. Each command is one or two HTTP calls with JSON in and JSON out. stdout carries only JSON; usage and diagnostics go to stderr. The native image starts in milliseconds, which matters because agents call it constantly.

```mermaid
flowchart LR
    CMD["taskplan create / claim / close / next / show ..."] --> CFG["Config<br/>TASKPLAN_URL, TASKPLAN_TOKEN,<br/>TASKPLAN_PLAN, config.yaml"]
    CMD --> HTTP["HTTP client"]
    HTTP --> API["/api/v1"]
    API --> HTTP --> OUT["stdout JSON<br/>exit code from HTTP status"]
```

Other commands: `server --local` (starts a local server in the background), `admin backup`, `runner`, `mcp` (stdio bridge), `context`, `vcs` (git trailers and GitHub events), and importers for Beads, GitHub, Jira and Linear.

### 14.2 MCP

The server exposes an MCP endpoint at `/mcp` (Streamable HTTP, same authentication as REST). Tools are generated from the same operation list as REST:

- Generic tools (`get_resource`, `list_resources`, `create_resource`, `patch_resource`, `delete_resource`).
- Task shortcuts (`create_task`, `claim_task`, `close_task`, `list_ready`, `claim_next`, ...).
- Admin tools (`replace_resource`, security types) are off by default.

`taskplan mcp` is a stdio bridge for clients that cannot use HTTP. It forwards JSON-RPC frames to `/mcp`.

### 14.3 Web UI

An Angular single-page app served by the server, calling only the public REST API and the SSE watch:

```mermaid
flowchart LR
    LOAD["Initial list<br/>per plan"] --> STORE["Client-side informer store<br/>signals"]
    WATCH2["SSE watch"] --> STORE
    STORE --> GRID["Task grid<br/>AG Grid Community<br/>sort and filter in the browser"]
    STORE --> BOARD["Board<br/>columns per status"]
    STORE --> DAGV["DAG view<br/>dagre layout"]
    STORE --> DET["Task detail<br/>comments, lease, runs"]
    AGG["Aggregation endpoints"] --> DASH["Dashboards<br/>Apache ECharts"]
    GRAPH["GET /graph"] --> DAGV
```

Only open-source libraries are used (AG Grid Community, Apache ECharts), because the UI ships inside a server that customers install themselves.

---

## 15. Deployment, observability and build

### 15.1 Deployment modes

| Mode | Shape |
| --- | --- |
| Local | `taskplan server --local`: one JVM, file backend in `$XDG_DATA_HOME/taskplan`, listens on 127.0.0.1 |
| Kubernetes, v1 | Helm chart: one server replica with a ReadWriteOnce volume, runner StatefulSets (one pod per host group with a persistent volume holding mirror and slots), ingress |
| Kubernetes, later | Two or more server replicas behind a load balancer on PostgreSQL; operators elect a leader through leases |

```mermaid
flowchart TB
    ING["Ingress"] --> SRV["taskplan server<br/>1 replica, RWO volume (v1)"]
    SRV --> VOL[("Data volume<br/>log, snapshots, audit, blobs")]
    RNPOOL["Runner StatefulSet per pool<br/>one pod per host group"] --> SRV
    RNPOOL --> PVC[("Persistent volume per pod<br/>mirror and slots")]
    USERS["Users, agents, UI"] --> ING
```

### 15.2 Observability

- **Metrics:** Prometheus at `/actuator/prometheus`. Include API latency per verb and type, watch counts, revision rate, claim conflicts (409s on lease create), admission hook latency and outcomes, operator queue depth and reconcile results, scheduling latency, taskrun outcomes and durations, and workspace phases per pool.
- **Logs:** structured JSON with resource keys.
- **Traces:** OpenTelemetry, with the trace id propagated from CLI to API to runner to taskrun.

### 15.3 Build and test

| Command | Does |
| --- | --- |
| `make build` | Server jar, CLI, UI |
| `make test` | All Maven tests (`./mvnw verify`) plus generated-code staleness checks |
| `make lint` | Spotless format check and compile with `-Werror` |
| `make codegen` | Regenerates `api/openapi.json`, Java models and TypeScript models |
| `make cli` | Native `taskplan` binary (or the jar launcher when native-image is unavailable) |
| `make cli-release` | Archives, portable jar and checksums in `dist/` |
| `make run-local` | Server on :8080 with data in `.taskplan-data/` |

Testing layers: contract tests for generic verbs per backend, property-based tests for claims and revision ordering, fault-injection tests for informer resume (drops, compaction, 410), runner integration tests on a real git fixture with submodules and sparse checkout, CLI golden-output tests, and Playwright smoke tests for the UI.

---

## 16. Glossary

| Term | Meaning |
| --- | --- |
| **Admission hook** | A synchronous validating or mutating check on writes: built-in, CEL expression or webhook |
| **API key** | Secret `tp_...` token belonging to a service account, shown once, stored hashed |
| **Body** | The type-specific part of a resource, validated against the type's schema |
| **Comment** | A note on a task, owned by the task, editable only by its author |
| **Day id** | `yyyy-mm-dd:N` task id, unique across the server |
| **Finalizer** | A name on an object that blocks its removal until the owning operator cleans up |
| **Informer** | Client cache kept in sync by list plus watch, resuming after disconnects |
| **Lease** | Time-limited claim on a resource (`expireTime` set by the server); an expired lease counts as absent |
| **Operator** | A reconcile loop that acts only through the public API, built-in or external |
| **Owner reference** | Link from a dependent to its owner; owners gone means the dependent is garbage-collected |
| **Plan** | Node in the hierarchy of containers that scopes visibility and references, not permissions |
| **Pool** | Group of workspaces sharing a selector, a mode (`push` or `pull`) and a run timeout |
| **Ready** | Task with open status, all blockers completed and no live lease; labelled `ready=true` |
| **Resource** | Flat JSON document identified by type, plan and id |
| **Revision / version** | Global, monotonic number of a write; the optimistic-concurrency token |
| **Role / role binding** | Named verbs on types, and their grant to principals (server-wide) |
| **Runner** | Process on a workspace host that runs taskruns, renews leases and reports status |
| **Scheduler** | Built-in operator that binds ready runner tasks to idle workspaces |
| **Short id** | Display form of a day id (`:N`, `d-1:N`) expanded by the CLI |
| **Taskrun** | One execution attempt of a task by a runner |
| **Type** | A resource kind, registered as a `type` resource (the CRD analogue) |
| **Workspace** | A reusable checkout (git worktree slot) on a host where taskruns execute |
