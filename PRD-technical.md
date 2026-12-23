# taskplan technical implementation notes

Dec 19, 2026 · @Arnaud

## Purpose

This document holds opinionated implementation choices for taskplan; the PRD stays implementation-neutral. Everything below is a proposal until marked decided. Defaults favour a JVM server on PostgreSQL deployed on Kubernetes, with a small native CLI.

Guiding constraints from the PRD: single client binary over REST/JSON only, generic resource core, change events with informers, MCP exposed for every endpoint, web UI served by the server.

## Language and runtime

Proposed: Java (current LTS) for the server and operators, and a native single-file binary for the CLI and runner.

| Component | Proposal | Alternatives | Rationale |
| --- | --- | --- | --- |
| API server + built-in operators | Java LTS, Spring Boot (WebFlux or virtual threads on MVC) | Quarkus, Micronaut; Go | Mature JSON/HTTP/OpenAPI tooling, Spring AI MCP server support, existing team expertise. Virtual threads make long-lived watch connections cheap without reactive code. |
| CLI (`taskplan`) | Go, static binary | Java + GraalVM native-image; Rust | Agents call it hundreds of times: needs \~10 ms startup and zero runtime dependency. Go gives trivial cross-compilation; native-image keeps one language but slows builds. |
| Runner (`taskplan runner`) | Same binary as the CLI (Go) | Separate JVM service | Runs on every workspace host; process supervision, git, containers are idiomatic in Go; one artifact to install. |
| Web UI | Angular, AG Grid Community, Apache ECharts, dagre | AG Grid Enterprise, Highcharts | Fixed by the PRD. Open-source licences only, because the UI ships inside a server that users install themselves. |

Code generation: OpenAPI is the contract; generate the Go client for the CLI and TypeScript client for the UI from it.

**Decided stack** (Dec 21, 2026)

| Concern | Decision |
| --- | --- |
| Server | Spring Boot (latest 4.x GA at scaffolding time), Spring MVC with virtual threads (`spring.threads.virtual.enabled=true`); no WebFlux |
| Java | JDK 25 (current LTS); `maven.compiler.release=25` |
| Server build | Maven 3.9+, with the Maven Wrapper (`mvnw`) committed so builds do not depend on a system Maven |
| CLI + runner | Go, one static binary `taskplan` (`CGO_ENABLED=0`), latest stable Go (1.24 or newer); cobra for commands |
| Identifiers | Java base package `org.taskplan` (server: `org.taskplan.server`); Go module path `taskplan/cli` (changed to the repository URL once a remote exists) |

Rejected: Quarkus and Micronaut (smaller ecosystem for Spring AI MCP, no team expertise gain), WebFlux (virtual threads give cheap long-lived watches without reactive code), Java + GraalVM native-image for the CLI (slow builds, harder cross-compilation, two build paths for one language), Rust (no team expertise).

## Storage

Decided (Dec 21, 2026): storage sits behind a small SPI with two backends. v1 ships the file-based backend (in-memory state, append-only JSONL log, snapshots; see "Alternative: file-based store" below), which also serves local mode. PostgreSQL, described first below, comes in a later milestone when HA or multi-instance is needed: one generic resource table, an event table written in the same transaction, and `ltree` for plan paths. No SQLite backend.

**Tables**

| Table | Columns (main) | Notes |
| --- | --- | --- |
| `resource` | `type`, `plan` (ltree), `id`, `version` bigint, `created_time`, `updated_time`, `created_by`, `updated_by`, `labels` jsonb, `body` jsonb | PK (`type`, `plan`, `id`); the only table holding current state |
| `event` | `revision` bigint PK, `type`, `plan`, `id`, `event_type`, `object` jsonb, `time` | Outbox and watch log; compacted after the retention window |
| `audit` | `revision`, actor, verb, resource key, patch or diff, time | Append-only, monthly partitions, never compacted |
| `type_def` | `type` (PK, name), `plan` (root), `builtin` bool, `id_strategy`, `scope`, `schema` jsonb, `indexed_fields` text[], `text_fields` text[], `printer_columns` jsonb, `references` jsonb, `version` bigint | Derived cache of the root-plan `type` resources (the source of truth is the `resource` table with `type` = `type`); reloaded on each change of a `type` resource (CRD analogue, see PRD.md Built-in type: type) |
| `id_counter` | day, next | Day-based ids: `UPDATE ... SET next = next + 1 RETURNING` in the create transaction |

**Indexes**

- `labels`: GIN (`jsonb_path_ops`) for label selectors (`ready=true`, `pool=x`).
- `plan`: GiST on ltree; ancestor visibility = `plan @> resource.plan` style queries (`a.b.c` sees rows whose plan is an ancestor or itself).
- Body fields declared `indexed` in the type: expression indexes created when the type is registered.
- Text search: generated `tsvector` over the type’s declared text fields (`title`, `spec`).

**Revision ordering caveat**

A plain sequence gives revisions in allocation order, not commit order: transaction 11 can commit before 10, and a watcher that advanced to 11 would miss 10. Options:

1. Single-row revision counter updated in each write transaction: serializes commits, guarantees gap-free order; simplest, enough for the expected write rate (hundreds of writes/s). Decided for the PostgreSQL backend.
2. Sequence + snapshot tracking (`pg_current_snapshot()` xmin): watchers only read up to the oldest in-flight transaction. Higher throughput, more complex.
3. Logical decoding (Debezium style) as the event source. Most scalable, heaviest to operate.

Alternatives considered: etcd (Kubernetes-faithful, but weak querying and 8 GB practical limit), FoundationDB (strong, but operationally exotic).

**Alternative: file-based store, no database**

A single server process keeps all resources in memory and persists them as an append-only JSON Lines event log plus periodic snapshots (the way etcd itself works: WAL + snapshot). Viable for taskplan because the core is generic and the write rate is low.

| Element | Design |
| --- | --- |
| Event log | `log/00000001.jsonl` segments; one line per write = the change event; `revision` = position in the log |
| Durability | `fsync` per write, with group commit (batch concurrent writes into one fsync) |
| Snapshot | `snapshot-<revision>.json` every N writes; startup = load latest snapshot + replay later log lines; truncate a partial last line after a crash |
| Indexes | In-memory maps: by key, by label, by plan ancestry, reverse `blockedBy`; rebuilt at startup |
| Watch | Tail of the in-memory log; resume by revision; segments older than retention deleted (410 Gone) |
| Archive | Closed tasks exported per day: `archive/2026/12/19.jsonl` (day ids make this natural); readable, greppable, git-friendly |

| Pros | Cons |
| --- | --- |
| Zero dependency: one binary + one directory; ideal local mode | Single instance only: no HA, no horizontal scaling (one replica, RWO volume on Kubernetes) |
| Strict revision order for free (single writer): removes the ordering caveat above | Dataset must fit in memory (100k tasks × 2 KB ≈ 200 MB: fine; millions of runs with logs: not) |
| Backup = copy a directory; restore = point to it | Indexes, field queries and text search are hand-written (or embed Lucene) |
| Very fast reads (memory) | Ad-hoc SQL analytics impossible without export |
| Data readable as plain JSON | Network file systems (Azure Files, NFS) have weak fsync and locking semantics: local SSD only |

Decided: hide storage behind a small SPI (get, list, put-if-version, delete, watch-from-revision). Ship the file backend first (local mode and small teams), add PostgreSQL when HA or multi-instance is needed. The generic core keeps that SPI small. Both backends must pass the same SPI contract test suite.

## API server

Proposed: one generic resource handler for every type. With the v1 file backend the server runs as a single instance holding state in memory; with the later PostgreSQL backend, server instances are stateless behind a load balancer, all state in PostgreSQL.

**HTTP conventions**

| Concern | Proposal |
| --- | --- |
| Base path | All REST endpoints under `/api/v1` (see PRD.md "API versioning and compatibility"); `/mcp`, `/` (UI) and `/actuator/*` outside it |
| Routing | One generic handler for `/plans/{plan}/{type}[/{id}]`; built-in shortcuts are thin aliases |
| Optimistic concurrency | `ETag` = `version`; replace and compare-and-set writes require `If-Match` (or `version` in body); 409 on mismatch. Merge-patch without a precondition is applied atomically to the latest version (C10, per-field last-writer-wins; the server retries internally on a concurrent write, bounded, then returns 409). Writers on disjoint fields never conflict. Clients that need a compare-and-set must send `If-Match`: lease renew, `workspace.usage` admission and the scheduler's task bind |
| Partial update | JSON Merge Patch (RFC 7396), `Content-Type: application/merge-patch+json` |
| Errors | Problem Details (RFC 9457), `application/problem+json`, stable `code` field mapped to CLI exit codes |

Error codes (implemented in `server/.../core/ErrorCode`; every problem document carries `code`, `type` = `urn:taskplan:error:<code>`, `instance` = request path; optional `errors[]` (JSON pointer + message), `resourceKey`, and error-specific members such as `hook`):

| code | HTTP | Meaning |
| --- | --- | --- |
| `not_found` | 404 | No such resource, or not visible to the caller |
| `already_exists` | 409 | Create on an existing type + plan + id |
| `version_conflict` | 409 | Optimistic concurrency check failed (`If-Match` or `version` on replace and compare-and-set writes) |
| `invalid` | 400 | Malformed or invalid request body |
| `schema_violation` | 422 | Body violates the type's JSON Schema |
| `cycle` | 422 | Write would close a cycle in `parent` or `blockedBy` |
| `idempotency_mismatch` | 422 | An `Idempotency-Key` was reused on create with a different plan, type or body |
| `invalid_reference` | 422 | `parent` or `blockedBy` names a missing or invisible task |
| `unauthorized` | 401 | No or invalid credentials |
| `forbidden` | 403 | Authenticated but not allowed |
| `compacted` | 410 | Watch from a revision older than the retention window |
| `admission_denied` | hook's choice | A write-time hook rejected the request; `hook` names it |
| `too_many_requests` | 429 | Rate limit |
| `internal` | 500 | Unexpected error; details are logged, not returned |
| Paging | Opaque `continue` token (revision + last key), `limit` max 500 |
| Selectors | `labelSelector=ready=true,pool=x`, `fieldSelector=status=unstarted` (declared fields only) |
| Ids in paths | Canonical `2026-12-19:123` as is (`:` legal in path segments) |

**Watch implementation**

- One event tailer per server instance: `LISTEN` on a channel notified after each commit, then reads `event` rows after its last revision (notification is only a wake-up, the table is the source of truth).
- In-memory ring buffer of recent events per instance; each watch is a filter over it: type, plan ancestry, label selector, RBAC.
- Transport: NDJSON over chunked HTTP for CLI and operators; SSE for the browser (native `EventSource`, auto-reconnect with `Last-Event-ID` = revision).
- Bookmark events every N seconds carry the current revision so idle watchers can resume without relisting.
- Endpoints: `GET /plans/{plan}/{type}?watch=true` (list selectors and `inherit` apply) and `GET /watch?types=a,b` across every plan (`plan` is a valid type there). NDJSON by default, SSE with `Accept: text/event-stream`.
- Event JSON: `{"event":"ADDED|MODIFIED|DELETED","version":N,"object":{...}}`, `{"event":"BOOKMARK","version":N}`, `{"event":"ERROR","error":{code,status,title,detail}}`. SSE frames carry the same JSON in `data`, the event name in `event` and the revision in `id`.
- Start: after `sinceVersion`, or after `Last-Event-ID`, which wins; without either, new events only. Every stream opens with a bookmark at its starting revision. A compacted revision, or one ahead of the server (restored store), is a 410 before streaming.
- End: at `timeoutSeconds` (at most `taskplan.watch.timeout`, default 1h), on overflow or at shutdown the stream just ends and the client resumes from its last `version`; an `ERROR` event means it must list again. A silent stream gets a bookmark (or an SSE comment when the revision has not moved) every `taskplan.watch.heartbeat` (15s).
- Each watch blocks one virtual thread, without Spring MVC async. 1000 idle watches: about 130 KiB of heap each, client sockets included (`WatchLoadTest`).
- Slow consumer: bounded per-watch buffer; on overflow the server closes the stream, the client resumes from its last revision.
- Resume older than the buffer: read from the `event` table; older than retention: 410 Gone.

**OpenAPI and MCP**

- OpenAPI document generated at runtime from built-in and registered types (one schema per type, generic paths instantiated per type).
- `GET /openapi.json` serves OpenAPI 3.1 and changes, with its `ETag`, when a type is registered, changed or removed. New endpoints are added to `OpenApiGenerator`; a test compares the document with the served routes.
- Names are stable, clients and tools are generated from them. Type `my-item` has `createMyItem`, `listMyItems`, `getMyItem`, `replaceMyItem`, `patchMyItem`, `deleteMyItem`; the fixed operations are `createPlan`, `getPlan`, `deletePlan`, `watchTypes`, `serverInfo`, `openapiDocument`. A watch is the list operation with `watch=true`, as OpenAPI allows one operation per path and method.
- Schemas per type: `MyItem` (system and body fields), `MyItem_Body` (the registered schema), `MyItem_Create`, `MyItem_Replace`, `MyItem_List`, `MyItem_Event`; shared ones are `Api_*`. The merged schemas leave out whole-object rules such as `oneOf`; `MyItem_Body` has them all.
- MCP server in-process (Spring AI MCP, Streamable HTTP at `/mcp`); tools generated from the same operation list; on type registration, emit `notifications/tools/list_changed`.
- Same authentication filter chain for REST, watch and MCP.

## Concurrency, ids and leases

**Write path (one transaction)**

1. Allocate the id if the type uses day counters (`id_counter` row update).
2. Admission: JSON Schema validation of the body, then validating hooks (holder check, plan visibility of references, `dag-cycle-check`).
3. Write `resource`: replace and compare-and-set with `UPDATE ... WHERE version = :expected` (create: `INSERT`, PK violation → 409); merge-patch without a precondition reads the latest row under `SELECT ... FOR UPDATE`, applies the patch, then writes (C10).
4. Bump the revision counter, set `version` = new revision.
5. Insert `event` and `audit` rows; `NOTIFY` after commit.

**Admission chain implementation**

- Hook registry: informer on `admission-hook` resources, compiled and cached per (plan, type, verb); plan inheritance resolved by walking the plan’s ancestors.
- Expression hooks: CEL via a JVM implementation (Google `cel-java` or `projectnessie/cel-java`), compiled once at hook registration, evaluated with a cost limit.
- Webhooks: HTTP client with per-hook timeout and circuit breaker; validating webhooks called in parallel, mutating ones sequentially.
- Webhook calls happen before the database transaction opens, so slow hooks never hold row locks; the transaction then re-checks `version` (a concurrent write in between yields 409 and the client retries).
- Metrics per hook: latency, rejections, errors, timeouts.
- `dag-cycle-check` reads a server-side edge index (task id → `blockedBy`, `parent`) updated synchronously on commit, not the ready operator's eventually consistent cache. It runs inside the write serialization: trivially with the single-writer file backend; with PostgreSQL later, task writes that change edges take a per-root-plan advisory lock. Reachability check = DFS from the new target over the in-memory index, bounded by the task graph visible from the plan.

**Ids**

- Day boundary computed by the server in a configured timezone (`taskplan.ids.timezone`, default UTC; decided); clients never compute ids. `GET /api/v1/info` exposes `timezone` and `today` for short-id expansion. Counters are keyed by the day string, so a timezone change never reissues an id.
- Counter scope: one server-wide counter per day for all plans and day-id types (decided); ids are globally unique.
- `Idempotency-Key` header on create: a retried create after a network failure returns the first result instead of a duplicate task. Important for agents.

**Leases and expiry**

- Proposed generic primitive: optional system field `expireTime` on any resource. The core treats an expired resource as absent (reads skip it, a create on its key replaces it) and a reaper deletes it. Claims and heartbeats then need no special code and no reaper delay.
- Claim = create `lease` with id = task id and an optional `ttl`; renew = merge-patch `ttl` with `If-Match`. The server sets `expireTime` = server now + `ttl` on both. `taskplan.lease.defaultTtl` (`PT30M`) applies when `ttl` is absent, and `taskplan.lease.maxTtl` (`PT24H`) caps it. Decided in PRD.md (Agent CLI open points).
- Only server time counts; client clocks are never trusted.

**Workspace admission**

- Merge-patch on `workspace.usage` with `If-Match`; on 409 the runner re-reads and retries if the access mode is still compatible.

## Operators and runner

**Built-in operators (in-process, Java)**

- Run inside the server process but go through an in-process API client with the same informer contract as external operators; no direct table access, so they stay replaceable.
- Leader election per operator via a `lease` resource when several server instances run.
- Rate-limited work queue keyed by resource (client-go workqueue analogue): dedup, exponential requeue on error.
- Set: ready-label, DAG validator (dangling ids after deletes, cycle backstop; labels `dagError=dangling|cycle`), pool, scheduler, workspace health, webhook dispatcher. No lease reaper operator: expiry is the core `expireTime` reaper.
- Ready-label: in-memory DAG built from the task cache; on a task change, recompute only its dependants; write `ready` via merge-patch.
- Operator SDKs for plugins: Java (same library as built-ins) and Go (shared with the runner).

**Runner (`taskplan runner`, Go)**

Invocation: `taskplan runner --pool taskplan-backend --slots 4 --root /var/lib/taskplan`.

| Step | Proposed implementation |
| --- | --- |
| Repository per host | One bare partial mirror per repository: `git clone --mirror --filter=blob:none`; slots are `git worktree`s of it, sharing objects (cheap slot creation, big win on monorepos) |
| Provision a slot | `git worktree add --detach <path> <baseRef>`, `git sparse-checkout set --cone <sparsePaths>`, `git submodule update --init --recursive --jobs 8`, then `setupCommands` |
| Clean a slot | `git reset --hard`, `git clean -ffdx` excluding `cachePaths`, same inside submodules, `git fetch`, `git checkout --detach <baseRef>` |
| Keep work before cleaning | Push `taskplan/<task-id>` branch (or store the diff as an artifact) |
| `shell` executor | `bash -lc` in the slot, own process group, timeout, kill group on cancel; env `TASKPLAN_TASK`, `TASKPLAN_PLAN`, `TASKPLAN_URL`, scoped token |
| `prompt` executor | Non-interactive agent CLI (e.g. `claude -p` with JSON output); prompt = `preprompt` + task `spec` + output of `contextCommands`; capture transcript, tokens, cost into the taskrun |
| `container` executor | Docker/Podman, slot bind-mounted (`:ro` for `readOnly` runs), network policy per pool |
| Logs and output | Chunked upload to the API (artifact resource) or object storage; live tail via the taskrun |
| Heartbeat | Renew workspace and task leases every TTL/3 |

Caveat: worktrees plus submodules have rough edges (submodule metadata per worktree, `git submodule update` cost); validate on the target monorepo early, fall back to full clones per slot if needed.

On Kubernetes (AKS): runner as a StatefulSet, one pod per host group, a persistent volume per pod holding the mirror and slots, so warm workspaces survive pod restarts.

## Web UI

Angular SPA built into the server artifact and served as static files; talks only to the public REST API and the SSE watch.

| Concern | Proposal |
| --- | --- |
| API client | Generated from OpenAPI (TypeScript) |
| State | Client-side informer: initial list + SSE watch into a signal-based store; views derive from it |
| Task grid | AG Grid Community with the client-side row model only: rows come from the informer store (paged list, then watch), and sort and filter run in the browser. No infinite scroll, no server-side row model, no row grouping. Sized for the target of 10 000 tasks per plan |
| Generic resource views | Columns from the type’s printer columns, so registered types get a grid and detail page without UI code |
| DAG view | dagre layout computed in the browser from the graph endpoint; cap node count, expand subtrees on demand |
| Charts | Apache ECharts (tree-shaken imports, used directly from a small Angular component) fed by aggregation endpoints, never by paging all tasks |
| Auth | OIDC login (authorization code + PKCE), same tokens as the API |

Never add `ag-grid-enterprise` or `highcharts` to `ui/package.json` (see the licensing decision under the open questions).

## Security, deployment, observability, testing

**Security**

- Humans: OIDC (Entra ID, Keycloak, any provider). Machines: service-account tokens (JWT signed by the server), one per agent, runner and external operator, permissions from their role bindings; API keys stored as salted hashes (e.g. SHA-256 with server pepper), compared in constant time.
- RBAC as resources: `role` (verbs on types) and `role-binding` (subjects → role, global, no per-plan bindings); compiled into an in-memory permission table refreshed by an informer; evaluated in the admission chain and in watch filtering.
- Runner tokens can only write taskruns, leases and workspaces of their own pool.
- `contextCommands` and `preprompt`: only principals with a dedicated permission may set them; runners execute them inside the slot sandbox (container executor or OS user per slot), never on the host as root.
- Secrets never stored in task bodies; executors receive them from the runner host (env or secret store reference).

**Deployment**

| Mode | Contents |
| --- | --- |
| Local | `taskplan server --local`: single JVM, file backend in a local data directory, UI on localhost |
| Kubernetes | Helm chart: server as 1 replica with a RWO volume (file backend, v1) or a Deployment with 2+ replicas and PostgreSQL (managed, e.g. Azure Database for PostgreSQL), runner StatefulSets per pool, Ingress |
| Artifacts | Server container image; CLI/runner binaries for linux/macos/windows on amd64/arm64 |

**Observability**

- OpenTelemetry traces across CLI → API → DB and runner → executor (trace id propagated in headers and to taskruns).
- Prometheus metrics: API latency per verb and type, watch count and lag, revision rate, claim conflicts, scheduling latency, queue depth, workspace phases per pool, run durations and outcomes.
- Structured JSON logs with resource keys.

**Testing**

- Core: contract tests of generic verbs per storage backend (Testcontainers PostgreSQL).
- Concurrency: property-based tests for claims and revision ordering (many writers, verify no lost events, no double claims).
- Informer resume: fault-injection tests (dropped streams, compaction, 410).
- Runner: integration tests on a real git monorepo fixture with submodules and sparse checkout.
- CLI: golden JSON output and exit-code tests against a test server.

## Technical decisions to take

- [x] Server stack: Spring Boot (proposed) vs Quarkus.

  Decided: Spring Boot 4.x on JDK 25, Spring MVC + virtual threads, Maven with wrapper. Rejected: Quarkus, Micronaut, WebFlux.
- [x] CLI and runner language: Go (proposed) vs Java native-image.

  Decided: Go (latest stable, 1.24+), cobra, single static binary for CLI and runner. Rejected: Java native-image, Rust.
- [x] Revision ordering: single-row counter (proposed for v1) vs snapshot tracking vs logical decoding.

  Decided: single-row revision counter for the PostgreSQL backend (the file backend gets strict order from its single writer). Rejected for now: snapshot tracking, logical decoding; revisit only if write throughput requires it.
- [x] `expireTime` as a core primitive (proposed) vs lease reaper operator.

  Decided: `expireTime` is an optional core system field on any resource (see "Leases and expiry"). The core treats an expired resource as absent and runs a core reaper that deletes it; no lease reaper operator. Only server time counts. Rejected: a `expiresAt` body field plus a reconciler (every type with a TTL would need its own operator, and expired leases would block claims until the next reconcile).
- [x] Watch transport: NDJSON for CLI/operators + SSE for browser (proposed) vs WebSocket everywhere.

  Decided: NDJSON over chunked HTTP for the CLI and operators, SSE for the browser (native `EventSource`, resume with `Last-Event-ID` = revision). Rejected: WebSocket everywhere (the watch is one-way, and it would need its own reconnect and resume protocol).
- [x] Local mode storage: SQLite vs embedded PostgreSQL.

  Decided: neither; local mode uses the file backend (zero dependency, one directory). Rejected: SQLite (a third backend to maintain), embedded PostgreSQL (heavy for local use).
- [ ] Workspace slots: worktrees on a shared mirror (proposed) vs independent clones; validate with submodules.
- [ ] Log and artifact storage: database, object storage (Azure Blob), or git branches.
- [x] AG Grid and Highcharts licensing.

  Decided: AG Grid Community (MIT) for all grids, and Apache ECharts (Apache-2.0) instead of Highcharts. The UI is distributed inside a self-hosted server, so every UI library must be free to redistribute. Terms checked in December 2026. Rejected: Highcharts (a product installed by customers needs an OEM licence, priced by quote and by an agreed number of developer seats and customer installations; the cheaper Internal and SaaS licences do not cover this), AG Grid Enterprise (needed only for row grouping and the server-side row model; licensed per developer and per deployment, listed at about $999 per developer, and a licence key would have to ship with the product), the Community infinite row model (block loading and token bookkeeping for no benefit: a plan fits in the browser and is already in the informer store).
- [ ] Plugin model for external operators: separate processes only, or also in-process JVM plugins.
- [x] Storage backend for v1: file-based log + snapshots (single instance) vs PostgreSQL (HA); both behind one storage SPI.

  Decided: file-based log + snapshots for v1 (single instance, local SSD only); PostgreSQL in a later milestone for HA, behind the same SPI and contract tests.
