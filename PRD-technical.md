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
| CLI (`taskplan`) | Java, picocli, GraalVM native-image | Go; Rust | Agents call it hundreds of times: needs \~10 ms startup and zero runtime dependency. native-image gives both and keeps one language; builds are slower. |
| Runner (`taskplan runner`) | Same binary as the CLI | Separate JVM service | Runs on every workspace host; one artifact to install. |
| Web UI | Angular, AG Grid Community, Apache ECharts, dagre | AG Grid Enterprise, Highcharts | Fixed by the PRD. Open-source licences only, because the UI ships inside a server that users install themselves. |

Code generation: OpenAPI is the contract; generate the Java client models (`client/`, used by the CLI and runner) and the TypeScript client for the UI from it.

**Decided stack** (Dec 21, 2026)

| Concern | Decision |
| --- | --- |
| Server | Spring Boot (latest 4.x GA at scaffolding time), Spring MVC with virtual threads (`spring.threads.virtual.enabled=true`); no WebFlux |
| Java | JDK 25 (current LTS); `maven.compiler.release=25` |
| Server build | Maven 3.9+, with the Maven Wrapper (`mvnw`) committed so builds do not depend on a system Maven |
| CLI + runner | Java, one binary `taskplan` (`cli/` module): picocli for commands, no Spring, GraalVM native-image (`-Pnative`), portable fat jar as fallback (decided Dec 23, 2026, replacing the earlier Go choice) |
| Identifiers | Java base package `org.taskplan` (server: `org.taskplan.server`; CLI and runner: `org.taskplan.cli`; shared client: `org.taskplan.client`) |

Rejected: Quarkus and Micronaut (smaller ecosystem for Spring AI MCP, no team expertise gain), WebFlux (virtual threads give cheap long-lived watches without reactive code), Go for the CLI and runner (a second language and toolchain, with no code shared with the server), Rust (no team expertise).

## Storage

Decided (Dec 21, 2026): storage sits behind a small SPI with two backends. v1 ships the file-based backend (in-memory state, append-only JSONL log, snapshots; see "Alternative: file-based store" below), which also serves local mode. PostgreSQL, described first below, comes in a later milestone when HA or multi-instance is needed: one generic resource table, an event table written in the same transaction, and `ltree` for plan paths. No SQLite backend.

**Tables**

| Table | Columns (main) | Notes |
| --- | --- | --- |
| `resource` | `type`, `plan` (ltree), `id`, `version` bigint, `created_time`, `updated_time`, `created_by`, `updated_by`, `labels` jsonb, `body` jsonb | PK (`type`, `plan`, `id`); the only table holding current state |
| `event` | `revision` bigint PK, `type`, `plan`, `id`, `event_type`, `object` jsonb, `previous_labels` and `previous_fields` jsonb (state before a modification, for selector transitions), `time` | Outbox and watch log; compacted after the retention window |
| `audit` | `revision`, actor, `impersonatedBy` (with `Taskplan-As`), verb, resource key, patch or diff, time | Append-only, monthly partitions, never compacted |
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
| Snapshot | `snapshot-<revision>.json` every N writes (`taskplan.store.file.snapshot-every-writes`, default 10000) and on shutdown; startup = load latest snapshot + replay later log lines; truncate a partial last line after a crash |
| Indexes | In-memory maps: by key, by label, by plan ancestry, reverse `blockedBy`; rebuilt at startup |
| Watch | Tail of the in-memory log; resume by revision; segments covered by a snapshot and older than 24 h or more than 10M revisions behind are deleted (410 Gone) |
| Archive | Closed tasks exported per day: `archive/2026/12/19.jsonl` (day ids make this natural); readable, greppable, git-friendly |

| Pros | Cons |
| --- | --- |
| Zero dependency: one binary + one directory; ideal local mode | Single instance only: no HA, no horizontal scaling (one replica, RWO volume on Kubernetes) |
| Strict revision order for free (single writer): removes the ordering caveat above | Dataset must fit in memory (100k tasks × 2 KB ≈ 200 MB: fine; millions of runs with logs: not) |
| Backup = copy a directory; restore = point to it | Indexes, field queries and text search are hand-written (or embed Lucene) |
| Very fast reads (memory) | Ad-hoc SQL analytics impossible without export |
| Data readable as plain JSON | Network file systems (Azure Files, NFS) have weak fsync and locking semantics: local SSD only |

**Backup and restore (file backend)**

- Backup is taken while the server runs; writers are not blocked. `taskplan admin backup --out <dir> [--data-dir <data dir>]` first calls `POST /api/v1/admin/snapshot` (admin role), which forces a snapshot and answers `{"revision": R}`. It then copies the data directory into `<dir>` (empty or new): the snapshot file for R first, then the log segments, audit files and the API key pepper. The `LOCK` file and unfinished `*.tmp` snapshots are not copied. A segment deleted by retention during the copy is skipped: the snapshot covers it.
- The same copy by hand: `POST /admin/snapshot`, then copy `snapshot-<R>.json` before the other files of the data directory.
- Restore: start a server with `taskplan.data-dir` pointing at the copy (a new directory, never over a live one). Startup loads the newest valid snapshot, replays later log lines and truncates a partial last line, so the restored revision is at least R. `FileResourceStoreBackupTest` checks that a backup taken under write load restores to exactly the committed history up to the restored revision.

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
| `busy` | 409 | Delete of a workspace with an unexpired lease or an unfinished taskrun, without `?force=true` |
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
| Paging | Opaque `continue` token (last sort key + `id`, plus a hash of the query; no revision, no expiry), keyset paging, `limit` max 500. Not snapshot-consistent across pages (decided, taskplan-m1u) |
| Selectors | `labelSelector=ready=true,pool=x`, `fieldSelector=status=unstarted` (declared fields only) |
| Ids in paths | Canonical `2026-12-19:123` as is (`:` legal in path segments) |

**Watch implementation**

- One event tailer per server instance: `LISTEN` on a channel notified after each commit, then reads `event` rows after its last revision (notification is only a wake-up, the table is the source of truth).
- In-memory ring buffer of recent events per instance; each watch is a filter over it: type, plan ancestry, label and field selectors, RBAC.
- Transport: NDJSON over chunked HTTP for CLI and operators; SSE for the browser, read with `fetch()` and a stream reader (`ui/src/app/core/informer/fetch-event-source.ts`) so that the watch sends the `Authorization: Bearer` header like every other call; it reconnects as `EventSource` does, with `Last-Event-ID` = revision. Rejected (taskplan-sru.16): native `EventSource` (it cannot send headers, so it cannot watch an authenticated server), a token in the URL, and a cookie (a second credential to issue and protect against CSRF).
- Bookmark events every N seconds carry the current revision so idle watchers can resume without relisting.
- Endpoints: `GET /plans/{plan}/{type}?watch=true` (list selectors and `inherit` apply) and `GET /watch?types=a,b` across every plan (`plan` is a valid type there). NDJSON by default, SSE with `Accept: text/event-stream`. The matching list is `GET /resources/{type}` (every plan; `labelSelector`, `fieldSelector`, `limit`, `continue`).
- Event JSON: `{"event":"ADDED|MODIFIED|DELETED","version":N,"object":{...}}`, `{"event":"BOOKMARK","version":N}`, `{"event":"ERROR","error":{code,status,title,detail}}`. SSE frames carry the same JSON in `data`, the event name in `event` and the revision in `id`.
- Start: after `sinceVersion`, or after `Last-Event-ID`, which wins; without either, new events only, or with `sendInitialEvents=true` the current matching list as ADDED events first (then a bookmark at the list revision). Every stream opens with a bookmark at its starting revision. Semantics (merge order, selector transitions, RBAC, bookmark rules) are in PRD.md, "Watch semantics". A compacted revision, or one ahead of the server (restored store), is a 410 before streaming.
- End: at `timeoutSeconds` (at most `taskplan.watch.timeout`, default 1h), on overflow or at shutdown the stream just ends and the client resumes from its last `version`; an `ERROR` event means it must list again. A silent stream gets a bookmark (or an SSE comment when the revision has not moved) every `taskplan.watch.heartbeat` (15s).
- Each watch blocks one virtual thread, without Spring MVC async. 1000 idle watches: about 130 KiB of heap each, client sockets included (`WatchLoadTest`).
- Slow consumer: bounded per-watch buffer; on overflow the server closes the stream, the client resumes from its last revision.
- Resume older than the buffer: read from the `event` table; older than retention: 410 Gone.

**OpenAPI and MCP**

- OpenAPI document generated at runtime from built-in and registered types (one schema per type, generic paths instantiated per type).
- `GET /api/v1/openapi.json` serves OpenAPI 3.1 and changes, with its `ETag`, when a type is registered, changed or removed. New endpoints are added to `OpenApiGenerator`; a test compares the document with the served routes.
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
- Expression hooks: CEL via Google `dev.cel:cel` (cel-java; `projectnessie/cel-java` is the fallback), compiled once at hook registration, evaluated with a server-wide cost limit (`taskplan.admission.cel.costLimit`). Variables: `object`, `oldObject`, `request` (`verb`, `user`, `plan`, `type`, `id`). Decided in PRD.md (open point on the expression language). In v1 expression hooks are validating only: a `mode: mutating` expression hook is refused with 400 when written (mutation via CEL is deferred). An expression that does not compile, or cannot return a bool, is refused with 422 when written; a stopped evaluation (cost limit) follows the hook's `failurePolicy`.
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
- Leader election per operator via a `lease` resource named `operator.<name>` in the root plan (`expireTime`, renewed every TTL/3) when several server instances run; only the holder runs the operator.
- Rate-limited work queue keyed by resource (client-go workqueue analogue): dedup, exponential requeue on error.
- Set: ready-label, DAG validator (dangling ids after deletes, cycle backstop; labels `dagError=dangling|cycle`), pool, scheduler, workspace health, webhook dispatcher. No lease reaper operator: expiry is the core `expireTime` reaper.
- Ready-label: in-memory DAG built from the task cache; on a task change, recompute only its dependants; on a lease change for a task (create, delete, or the reaper's `DELETED` for an expired lease), recompute that task; write `ready` via merge-patch.
- Operator SDKs for plugins: Java (`operator-sdk/`). A Go SDK is a later, separate deliverable.

**Runner (`taskplan runner`, Java)**

Invocation: `taskplan runner --pool taskplan-backend --slots 4 --root /var/lib/taskplan`.

| Step | Proposed implementation |
| --- | --- |
| Repository per host | One bare partial repository per repository URL (`git init --bare` + remote `origin` with `blob:none`, refspec `+refs/heads/*:refs/remotes/origin/*`); slots are `git worktree`s of it, sharing objects. Not `clone --mirror` (see Git spike below) |
| Provision a slot | `git worktree add --detach --no-checkout <path> origin/<baseRef>`, `git sparse-checkout set --cone <sparsePaths>`, `git checkout --detach origin/<baseRef>`, then for each submodule inside the cone `git submodule init` and `update --force --reference <submodule mirror>`, then `setupCommands` |
| Clean a slot | `git fetch --prune` on the shared repository, `git reset --hard`, `git checkout --detach origin/<baseRef>`, submodule update as above, `git reset --hard` in submodules, then `git clean -ffdx` excluding `cachePaths`, also in submodules (clean comes last) |
| Keep work before cleaning | Push `taskplan/<task-id>` branch (or store the diff as an artifact) |
| `shell` executor | `bash -lc` of the task's `shellCommand` (a privileged field; never `spec`) in the slot, own process group, timeout, kill group on cancel; env `TASKPLAN_TASK`, `TASKPLAN_PLAN`, `TASKPLAN_URL`, scoped token; `TASKPLAN_SLOT` marks its processes, so that a restarted runner kills those a killed one left (Linux `/proc`) |
| `prompt` executor (deferred, not launched in v1) | Non-interactive agent CLI (e.g. `claude -p` with JSON output); prompt = `preprompt` + task `spec` + output of `contextCommands`, each wrapped in `<task-data>` delimiters (PRD.md, Prompt composition); capture transcript, tokens, cost into the taskrun |
| `container` executor (deferred, not launched in v1) | Docker/Podman, slot bind-mounted (`:ro` for `readOnly` runs), network policy per pool |
| Logs and output | Chunked upload to the API (artifact resource; blob files on the server's disk in v1, object storage later); live tail via the taskrun |
| Heartbeat | Renew workspace and task leases every TTL/3 |

**Git spike (taskplan-98b.4, December 2026): use worktrees on a shared partial repository.** Scripts in `cli/src/test/gitspike/`: `fixture.sh` (bare monorepo with 2 submodules, reusable by the provisioning tests), `slot.sh` (the recipe above, the reference for the runner), `spike.sh` (measurements and probes). Git 2.43.0, 16 cores, local NVMe, `file://` remote (no network latency), 20,004 files, 100 commits, about 360 MB per full clone; times vary by some tens of percent between runs.

| Sparse cone = one service + `libs` unless said | Time |
| --- | --- |
| Full clone with submodules, per slot (362 MB) | 7-9 s |
| Partial sparse clone, per slot, no sharing (150 MB) | 3 s |
| Create the shared repository (3 MB) | 0.4 s |
| First slot (fetches blobs, creates submodule mirrors) | 4.2-4.4 s |
| Further slot | 1.7-1.9 s |
| Full-tree slot, cold / warm blobs | 5-7 s / 3-4 s |
| Clean, nothing new or one new commit | 0.8-1 s |

The shared repository was 107 MB with five slots, two of them full-tree (worktree files not included).

Findings, each handled by `slot.sh`:

- `clone --mirror` maps `refs/*:refs/*`: `fetch --prune` deletes branches created in slots, fetch fails while a slot has a fetched branch checked out, and a plain `git push` in a slot deletes remote branches.
- `worktree add` without `--no-checkout` checks out, and downloads, the whole tree before the cone is set.
- `submodule update --init --recursive` also checks out submodules outside the cone.
- Each worktree clones its own copy of every submodule (41 MB per slot in the fixture; 2 MB with a shared `--reference` mirror per submodule).
- Plain concurrent fetches in 4 slots failed 30 times out of 40 (`cannot lock ref`); serialized with `flock` on the shared repository, none failed.
- `git gc` fails on a bare partial repository when writing bitmaps: set `repack.writeBitmaps=false`. Automatic gc is off; the runner schedules it.
- `cachePaths` are passed as `git clean -e` patterns: `node_modules` matches at any depth, submodules included; a leading `/` anchors at the root of the superproject or of each submodule.
- Partial clone fetches missing blobs on demand. With the remote down, a warm slot still provisions, but reading history that needs unfetched blobs fails.
- `git worktree remove` needs `--force` for a slot with submodules.

Not covered: the real target monorepo, network latency, authentication, nested submodules, a changed submodule URL (`submodule sync`), LFS. Fall back to independent clones per slot only if the target repository breaks the recipe.

**Provisioning (taskplan-98b.6).** `<root>` holds `mirrors/<hash of the URL>` (the shared repository), `slots/<n>` (the worktree, the workspace `path`), `slots/<n>.json` (what it was provisioned from, written on success) and `logs/slot-<n>.log`. One runner process per slot directory: two runners on a host need different `--root`. A workspace goes `provisioning` → `idle`, or `broken` with the failed step and the end of its output in `message`. The slot is deleted and provisioned anew when the pool's `repository`, `sparsePaths` or `submodules` change, when `reuseCount` reaches `maxReuses`, and for a `broken` workspace (a failed provisioning is retried only after a pool change or a runner restart). Only an unused workspace is touched. Without `submodules` in the template, none is initialised; `all` or a list selects among those inside the cone. `setupCommands` run as the runner's user, outside any sandbox, without its `TASKPLAN_*` variables.

**What a task leaves in the git directories (taskplan-sru.28).** The slots share one repository and one OS user, so a task can write hooks and config that git would run for other slots and later tasks. The provisioner runs git with `core.hooksPath=/dev/null`, `core.fsmonitor=false` and `GIT_NO_REPLACE_OBJECTS=1`. Before it provisions, keeps work or cleans, it deletes `hooks` and `info/attributes` and writes the config anew from a fixed list of entries, in the shared repository and, for a used slot, in its administrative directory and submodule repositories (`GitDirs`). Other entries that a setup command or a task puts in the repository config (`user.name`, a husky `core.hooksPath`, git-lfs filters) are therefore lost: put them in the runner user's git config. A submodule whose repository is outside the slot makes the workspace `broken`. This does not isolate tasks that run at the same time, nor protect the runner user's own files. Credentials in URLs are masked in the provisioning log and in `message`.

**Cleaning (taskplan-98b.7).** A read-write run leaves its workspace `cleaning`. The runner first saves what differs from the commit recorded at the last provisioning or cleaning (`slots/<n>.base`): commits, modified and new files, submodules included, ignored files and `cachePaths` excluded. With `template.pushRemote` it pushes `taskplan/<task-id>` (`:` written `-`, never forced; `...-run-<run-id>` when the remote refuses); otherwise, and always for work inside submodules, it writes a `git diff --binary`, stored as a `diff` artifact of the run. A diff over the 256 KiB inline cap, or one the server does not take, stays in `<root>/kept/`, for the retention (below). The kept work is added to the task's `outputRefs`. Then the slot is reset to `origin/<baseRef>` and `reuseCount` incremented; `setupCommands` are not run again. A tree that cannot be read or restored makes the workspace `broken`, not reprovisioned until the pool changes or the runner restarts. Reprovisioning also saves the work first, best effort. The run is told to the runner with `recordRun`; without it, it is looked up among the taskruns of the runner's plan and its sub-plans. A runner serves the tasks of its plan and sub-plans (`subtree=true`), in push and pull mode: those are the tasks its workspaces are visible to. A taskrun and its artifacts are created in the plan of their task.

**Run output and retention (taskplan-sru.29).** The output of a run is written to `<root>/runs/<taskrun-id>.log` and uploaded from that file by a thread of its own, so that a slow server delays neither the command nor the lease renewal. An upload is made again while the server is out of reach (transport error, 429, 502, 503, 504), 5 times after another server error; a refused chunk is skipped. After the command ends the task lease is renewed while the uploads end, for at most 2 minutes, and a stopping runner does not retry. What could not be sent stays in the log file only. Run logs and `kept/*.diff` files not written for `--retention` (default 30 days, `0` keeps them forever) are deleted at start and then every hour.

**Lost slots (taskplan-sru.15).** A runner never gives a slot up. One that could not be registered or leased at start, whose workspace lease another principal took, or whose workspace was deleted (after its cleanup) is registered and leased again, after a delay of TTL/3 that doubles up to 5 minutes. Losing the workspace lease cancels the run on it: the taskrun is `failed` with reason `stuck` and the task goes back to `unstarted`, still bound to the workspace (only the holder of a workspace lease may unbind its tasks). When no slot is held and each was refused 5 times in a row, `taskplan runner` exits with the "unavailable" code, for its supervisor to restart it. A workspace deleted by a pool scale down is registered again too.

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

- Humans: OIDC (Entra ID, Keycloak, any provider). Machines: service-account tokens (JWT signed by the server), one per agent, runner and external operator, permissions from their role bindings; API keys stored as salted hashes (e.g. SHA-256 with server pepper), compared in constant time; an API key may carry an optional `roles` subset, whose effective rights are the intersection with its service account’s bindings.
- RBAC as resources: `role` (verbs on types) and `role-binding` (subjects → role, global, no per-plan bindings); compiled into an in-memory permission table refreshed by an informer; evaluated in the admission chain and in watch filtering.
- Built-in definitions (taskplan-sru.24): the built-in types, roles, role bindings and admission hooks are written at startup with the label `builtin-revision=<n>` (`BuiltinDefinitions.REVISION`, increased with every change to any of them; a test pins their digest). A stored one is upgraded when it is unedited (`updatedBy` is still `system`) and its revision is older (no label = 0), so data directories from before the label are upgraded too, and an older replica never downgrades. An edited one is kept, with a warning at startup, and gets no later fixes. A deleted role or binding is created again (deleting an edited one is how to reset it). A deleted built-in hook stays deleted: its rule is off until an admin creates the hook again (that copy is the admin's and is not upgraded). The server knows of the delete from the audit log. Built-in types cannot be deleted.
- Built-in roles (taskplan-dxp.5): label `builtin=true`; an operator's edit survives restart. Rules, as `{types: verbs}` (`READ` = get, list, watch; `WRITE` = create, update, patch, delete):
  - `admin`: `*`: `*`.
  - `planner`: `plan`, `task`, `comment`: READ, WRITE, `set-privileged-fields`.
  - `agent`: `task`: READ, `patch`; `comment`: READ, `create`; `lease`: READ, `create`, `patch`, `delete` (`lease-holder-check` limits `patch` and `delete` to the holder).
  - `runner`: `task`: READ, `patch`; `taskrun`, `workspace`, `lease`: READ, WRITE; `workspace-pool`: READ.
  - `scheduler`: `task`, `workspace`: READ; `task`: `bind`; `lease`: `lead-operator` (with its lease verbs). Only principals with `lead-operator` or `manage-security`, and `system:*`, may create `operator.<name>` leases (`lease-ready-check`). A data directory created before this verb gets it with the upgrade of the `role` type and roles; where these were edited, grant an external operator the verb `*` on `lease`.
  - `viewer`: `*`: READ. The security types are excluded by the authorizer, not by the rule: a read of `role`, `role-binding`, `service-account`, `api-key` or `admission-hook` also needs `manage-security`, so a wildcard read grant does not expose them.
  - Binding `bootstrap-admin` (`roleRef: admin`) grants the bootstrap admin principal `user:admin`. The break-glass principals bypass the table anyway, so the binding is the visible record, not the only grant.
  - The user name `admin` is reserved for the bootstrap token: an OIDC token whose user name (username claim, else `sub`) is `admin` is refused with 401. Migration: a person whose identity-provider user name is `admin` must get another one, and a role binding meant for them must name it (bindings naming user `admin` now apply to the bootstrap token only). Scoped tokens issued from such a login before the upgrade stay valid until they expire (24 h at most); to end them at once, replace the token signing keys and restart (this voids every scoped token; `deploy/helm/README.md` says where the keys are). Also review the API keys and role bindings such a login may have created.
  - `runner` also holds `impersonate`, limited by its admission check to the agent of its taskrun and to comment create (see Security and permissions in PRD.md).
  - The admission hook `task-field-limit` limits a `runner` patch to the status, outputs, workspace release and a new `review=required` label, and an `agent` patch to the tasks it holds (not field-level RBAC, decided in PRD.md). `set-privileged-fields` is enforced by `privileged-fields` and `bind` by `binding-owner`.
- Runner tokens can only write taskruns, leases and workspaces of their own pool.
- `contextCommands`, `preprompt` and `shellCommand`: only principals with a dedicated permission may set them. Runners execute context commands inside the slot sandbox (container executor or OS user per slot), never on the host as root (deferred: the v1 runner runs no context commands, PRD.md, Executors in v1); `shellCommand` runs on the runner host as the runner's user.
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
  - Exported on `/actuator/prometheus` (authenticated like the other `/actuator` paths except health and info). Meter names are dotted in code and underscored in Prometheus (`taskplan.api.requests` → `taskplan_api_requests_seconds_*`). Implemented in `server/.../metrics` (taskplan-17k.4):
    - `taskplan.api.requests` (timer; tags `verb`, `type`, `status`): verbs `get`, `list`, `create`, `replace`, `patch`, `delete`; a type that is not registered counts as `unknown`.
    - `taskplan.watch.requests` (counter, `status`), `taskplan.watch.subscribers` and `taskplan.revision.latest` (gauges). Watch lag is not measured yet.
    - `taskplan.revisions` (counter, `type`): committed writes, the revision rate.
    - `taskplan.claim.conflicts` (counter): lease creates answered 409.
    - `taskplan.admission.hook` (timer; `hook`, `phase`, `outcome` = `allowed`, `rejected`, `error`, `timeout`): latency, rejections, errors and timeouts per hook.
    - `taskplan.operator.queue.depth` (gauge, `controller`), `taskplan.operator.reconcile` (timer, `controller`, `result`), `taskplan.operator.leader` (gauge, `controller`).
    - `taskplan.scheduling.latency` (timer): taskrun creation to start (bound → running; ready → bound is not measured yet).
    - `taskplan.taskrun.outcomes` (counter, `phase`) and `taskplan.taskrun.duration` (timer, `phase`): finished taskruns.
    - `taskplan.workspaces` (gauge, `pool`, `phase`): workspaces per pool and phase, from the `pool` label.
  - The runner's own `/metrics` endpoint is not implemented yet.
- Structured JSON logs with resource keys.

**Testing**

- Core: contract tests of generic verbs per storage backend (Testcontainers PostgreSQL).
- Concurrency: property-based tests for claims and revision ordering (many writers, verify no lost events, no double claims).
- Informer resume: fault-injection tests (dropped streams, compaction, 410).
- Runner: integration tests on a real git monorepo fixture with submodules and sparse checkout.
- CLI: golden JSON output and exit-code tests against a test server.
- Web UI: unit tests with fake watch sources; browser smoke tests with a mocked API (`npm run e2e`); live updates against a real server with authentication on (`npm run e2e:server` in `ui/`, needs the server jar).

## Technical decisions to take

- [x] Server stack: Spring Boot (proposed) vs Quarkus.

  Decided: Spring Boot 4.x on JDK 25, Spring MVC + virtual threads, Maven with wrapper. Rejected: Quarkus, Micronaut, WebFlux.
- [x] CLI and runner language: Go (proposed) vs Java native-image.

  Decided (Dec 23, 2026, replacing the earlier Go choice): Java with picocli and GraalVM native-image, a single binary for CLI and runner. Rejected: Go, Rust.
- [x] Revision ordering: single-row counter (proposed for v1) vs snapshot tracking vs logical decoding.

  Decided: single-row revision counter for the PostgreSQL backend (the file backend gets strict order from its single writer). Rejected for now: snapshot tracking, logical decoding; revisit only if write throughput requires it.
- [x] `expireTime` as a core primitive (proposed) vs lease reaper operator.

  Decided: `expireTime` is an optional core system field on any resource (see "Leases and expiry"). The core treats an expired resource as absent and runs a core reaper that deletes it; no lease reaper operator. Only server time counts. Rejected: a `expiresAt` body field plus a reconciler (every type with a TTL would need its own operator, and expired leases would block claims until the next reconcile).
- [x] Watch transport: NDJSON for CLI/operators + SSE for browser (proposed) vs WebSocket everywhere.

  Decided: NDJSON over chunked HTTP for the CLI and operators, SSE for the browser (read with `fetch()` since taskplan-sru.16, not native `EventSource`, to send the bearer token; resume with `Last-Event-ID` = revision). Rejected: WebSocket everywhere (the watch is one-way, and it would need its own reconnect and resume protocol).
- [x] Local mode storage: SQLite vs embedded PostgreSQL.

  Decided: neither; local mode uses the file backend (zero dependency, one directory). Rejected: SQLite (a third backend to maintain), embedded PostgreSQL (heavy for local use).
- [x] Workspace slots: worktrees on a shared mirror (proposed) vs independent clones; validate with submodules.

  Decided: worktrees of one shared bare partial repository per host, with a shared mirror per submodule (recipe and measurements under "Runner"). Rejected: independent clones per slot (in the fixture, 3 s for a partial sparse clone against under 2 s for a further slot, 7 to 9 s for a full clone, and no object sharing).
- [x] Log and artifact storage: database, object storage (Azure Blob), or git branches.

  Decided: artifact metadata in the resource store; artifact content inline up to 256 KiB, larger content uploaded in chunks and kept as blob files in the server's data directory (outside the resource log), capped by `taskplan.artifact.maxSize` (default 64 MiB). Object storage (Azure Blob) comes later behind the same content interface and `contentRef`. Rejected: content in the database or log (snapshot and replay cost, and the restart target), object storage in v1 (an external dependency for a single-instance local-SSD deployment), git branches for logs (logs are not code; runs without a branch still need output).
- [x] AG Grid and Highcharts licensing.

  Decided: AG Grid Community (MIT) for all grids, and Apache ECharts (Apache-2.0) instead of Highcharts. The UI is distributed inside a self-hosted server, so every UI library must be free to redistribute. Terms checked in December 2026. Rejected: Highcharts (a product installed by customers needs an OEM licence, priced by quote and by an agreed number of developer seats and customer installations; the cheaper Internal and SaaS licences do not cover this), AG Grid Enterprise (needed only for row grouping and the server-side row model; licensed per developer and per deployment, listed at about $999 per developer, and a licence key would have to ship with the product), the Community infinite row model (block loading and token bookkeeping for no benefit: a plan fits in the browser and is already in the informer store).
- [x] Plugin model for external operators: separate processes only, or also in-process JVM plugins.

  Decided: separate processes only for third-party operators (any language; Java and Go SDKs); built-in operators run in-process through an in-process API client with the same informer contract, so they keep no direct table access. No in-process third-party JVM plugins in v1. Leader election per operator: a `lease` resource named `operator.<name>` in the root plan, with `expireTime`, renewed every TTL/3 (server time only); only the holder runs the operator, so several server replicas are safe. Rejected: in-process third-party JVM plugins (shared classloader, memory and failure domain, plus a stable JVM plugin ABI to maintain).
- [x] Storage backend for v1: file-based log + snapshots (single instance) vs PostgreSQL (HA); both behind one storage SPI.

  Decided: file-based log + snapshots for v1 (single instance, local SSD only); PostgreSQL in a later milestone for HA, behind the same SPI and contract tests.
