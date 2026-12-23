# taskplan PRD

Dec 19, 2026 · @Arnaud

## Purpose

This PRD defines taskplan, a task DAG tracker for AI agents, positioned as an alternative to Beads, Linear, Jira and GitHub Issues. This first draft fixes the **minimal common baseline**: the concepts all four systems share, which the new product must support from v1 to be credible as a replacement and to allow import/export.

Status: draft. Differentiators, architecture and roadmap sections are placeholders, filled in later iterations.

## Reference systems

The four systems differ mainly in deployment model and audience; their core work-item model is largely the same.

| System | Model | Primary audience | ID scheme | Programmatic access |
| --- | --- | --- | --- | --- |
| Beads (`bd`) | Local-first CLI, embedded DB synced through git | AI coding agents, solo devs | Short hash IDs (`bd-a1b2`) | CLI with JSON output |
| Linear | SaaS, client-server | Product/engineering teams | Team key + number (`ENG-123`) | GraphQL API, webhooks |
| Jira | SaaS or self-hosted, client-server | Enterprises, all team types | Project key + number (`PROJ-123`) | REST API, webhooks, JQL |
| GitHub Issues | SaaS, attached to a repository | Open-source and repo-centric teams | Per-repo number (`#123`) | REST + GraphQL API, webhooks |

Characteristics listed from general product knowledge; verify version-specific details before relying on them.

## Core work item

Every system centres on one entity, the issue, with the same minimal field set. v1 must provide all fields marked MUST.

| Field | Requirement | Notes |
| --- | --- | --- |
| ID | MUST | Stable, human-readable, short; immutable after creation |
| Title | MUST | Single line, required |
| Description | MUST | Markdown body |
| Status | MUST | One of five fixed categories: backlog, unstarted, started, completed, canceled (see Workflow) |
| Type | MUST | At least bug, feature, task, epic; extensible |
| Priority | MUST | Ordered scale, \~5 levels including “none” |
| Assignee | MUST | Zero or one in v1; multi-assignee optional (GitHub allows several) |
| Reporter / creator | MUST | Set automatically |
| Labels | MUST | Free-form, many-to-many |
| Created / updated / closed timestamps | MUST | Set automatically, UTC |
| Container | MUST | Project, team or repo that scopes the ID |
| Parent | MUST | Single parent for hierarchy (epic → story → sub-task) |
| Estimate | SHOULD | Points or time; Beads and GitHub lack a native field |
| Due date | SHOULD | Optional date |
| Milestone / iteration | SHOULD | Linear cycles, Jira sprints/versions, GitHub milestones |
| Custom fields | SHOULD | Typed key/value; Jira and GitHub Projects rely on them heavily |
| Close reason | SHOULD | Done vs won’t do vs duplicate (GitHub `state_reason`, Jira resolution) |

## Workflow

All four systems reduce to the same status categories. v1 has exactly these five categories and no custom status names: every task `status` is one of them, so that reports, the “ready” query and imports work the same way in every container. Custom status names per container (each bound to one category) are a later extension, to be added as an optional `statusName` field validated against a per-plan workflow resource that maps names to categories.

*Diagram: Five status categories cover all four systems (status categories · 4 forward steps, 1 exit)*

Every status belongs to one of these fixed categories (v1: no custom names)\
Backlog · triage, backlog\
Unstarted · todo, ready\
Started · in progress, review\
Completed · done, closed\
Canceled · won't do, duplicate\
abandoned\
Blocked is derived from open blockers, not a category (Beads stores it as a status); it is never stored in `status`

Open and closed are the only states GitHub knows natively; Backlog, Unstarted and Started all map to open, Completed and Canceled to closed with a close reason.

## Relations and hierarchy

All four systems model two distinct graphs: a **hierarchy tree** (parent/child) and a **typed link graph** between issues. v1 must support both, with blocking links forming a DAG.

| Relation | Semantics | MUST / SHOULD | Present in |
| --- | --- | --- | --- |
| Parent → child | Decomposition; one parent per issue | MUST | All four (GitHub via sub-issues) |
| Blocks / blocked by | Ordering constraint; drives “ready” computation | MUST | All four (GitHub via issue dependencies) |
| Relates to | Non-ordering association | MUST | Beads, Linear, Jira; GitHub via cross-references |
| Duplicates | Closes one issue in favour of another | SHOULD | Linear, Jira, GitHub (close reason) |
| Discovered from | Provenance: issue found while working another | SHOULD | Beads (agent-oriented) |

Requirements derived from this baseline:

- Cycle detection on blocking links; reject edges that create a cycle.
- A “ready” query: open issues with no open blockers (Beads `bd ready` is the reference behaviour).
- Links are bidirectional in reads (A blocks B ⇔ B blocked by A) but stored once.
- Cross-container links allowed (issue in project A blocks issue in project B).

## Collaboration, search and integration

Beyond the data model, every system ships the same set of surrounding capabilities.

**Collaboration**

- Comments on issues: Markdown, editable, ordered by time.
- Activity history: immutable audit log of field changes (who, what, when).
- Mentions of users and issues inside text, resolved to links.
- Notifications / subscriptions on issue changes (Beads excepted: single-user, local).

**Search and views**

- Filter by any core field (status, assignee, label, type, priority, container, dates).
- Full-text search on title, description, comments.
- Saved queries / views; a query language is SHOULD (Jira JQL, GitHub search qualifiers, Linear filters).
- List and board (kanban by status) views for UI clients.

**Integration**

- Public API covering 100% of UI operations (REST and/or GraphQL; Beads via CLI JSON).
- Webhooks / change events for create, update, comment, link, close.
- Machine-readable output (JSON) for every read, a hard requirement for AI-agent use.
- VCS linkage: reference issue IDs in commits/PRs, auto-close on merge (SHOULD).
- Import from and export to the four reference systems (SHOULD for v1, at least JSONL export).

**Access**

- Users, authentication, and role-based permissions per container (MUST for client-server).
- API tokens for agents and automation.

## Concept mapping

Same concept, four vocabularies. This table drives the import/export mappers.

| Concept | Beads | Linear | Jira | GitHub Issues |
| --- | --- | --- | --- | --- |
| Work item | Issue | Issue | Issue | Issue |
| Container | Repo / database | Team (+ Project) | Project | Repository |
| Status | open, in\_progress, blocked, closed | Workflow states in categories (Triage, Backlog, Unstarted, Started, Completed, Canceled) | Workflow statuses in categories (To Do, In Progress, Done) | open / closed + Projects Status field |
| Close reason | Close reason text | Completed vs Canceled state | Resolution field | `state_reason`: completed, not\_planned, duplicate |
| Type | bug, feature, task, epic, chore | Labels (no native type) | Issue type (Epic, Story, Task, Bug, Sub-task) | Org-level issue types |
| Priority | 0–4 | No priority, Urgent, High, Medium, Low | Highest → Lowest | Labels or Projects field |
| Hierarchy | parent-child dependency | Sub-issues; Project; Initiative | Epic → issue → sub-task | Sub-issues |
| Blocking | blocks dependency | blocks / blocked by | Issue link “blocks” | Issue dependencies |
| Iteration | — | Cycle | Sprint, Fix version | Milestone, Projects iteration |
| Estimate | — | Estimate (points) | Story points, time tracking | Projects number field |
| Custom fields | — | Limited | Extensive | Projects fields |
| Query | CLI flags | Filters | JQL | Search qualifiers |

## Problem statement

TBD: gaps in the reference systems this product addresses.

## Goals and non-goals

TBD.

## Target users and personas

TBD: human teams, AI agents, or both.

## Differentiators

taskplan is designed like Kubernetes: a minimal, generic API server over an internal store, where every concept is a first-class resource and the control plane knows nothing about what resources mean. Simplicity and extensibility come from that split, not from features.

**Kubernetes analogy**

| Kubernetes | taskplan |
| --- | --- |
| kube-apiserver | taskplan server: generic CRUD, list, watch over JSON resources |
| etcd, never accessed directly | Internal storage, reachable only through the API |
| Namespace | Plan: isolation unit for resources, permissions, quotas |
| Kind / resource | Type (`task`, `comment`, `lease`, ...) |
| Object name | id |
| CustomResourceDefinition | Type registered at runtime, no server code change |
| Labels + selectors | Labels on every resource, selector queries |
| resourceVersion | Optimistic concurrency token on every write |
| Watch | Change stream per type / plan (also answers the live UI question) |
| Controllers / operators | Reconcilers outside the core: ready computation, DAG validation, webhooks |
| kubectl | `taskplan` CLI |

**Resource model**

- Identity = `type` + `plan` + `id`; unique, immutable. REST path: `/plans/{plan}/{type}/{id}`, list at `/plans/{plan}/{type}`.
- A resource is a flat JSON document with very few fields: a small system envelope plus an opaque body.
- System fields (set by the server): `type`, `plan`, `id`, `version`, `createdTime`, `updatedTime`, `labels`, `expireTime` (optional, see below).
- `expireTime` (optional, server time only): an expired resource is treated as absent: reads and lists skip it, a create on its key replaces it, and the core reaper deletes it later. Claims and heartbeats need no special code and no operator.
- Body fields: anything the type needs (e.g. task: `title`, `status`, `priority`, `blockedBy`); the core stores and returns them without interpreting them, apart from validating them against the type's optional JSON Schema.
- Generic verbs for every type: create, get, list (label selector + simple field filters), replace (with `version`), merge-patch, delete, watch.
- Concurrency (C10): a merge-patch may be sent without a `version` precondition. The server applies it atomically to the latest version inside the write transaction, so writers that touch disjoint fields (agent fields, scheduler `workspace`, runner status, the ready operator's `labels.ready`) never conflict; for the same field, the last writer wins. Replace and compare-and-set writes (lease renew, workspace `usage` admission, the scheduler's task bind) must send the expected `version` and get 409 on mismatch.

  Decided: option (b), per-field merge-patch with `version` required only for replace and compare-and-set. Rejected: a `/status` subresource with its own RBAC verb (a second write path for the same resource and a second resource to watch), and server-side-apply managed fields (ownership bookkeeping per field is more than the v1 generic core needs). The admission hooks still see the full merged result, so the guard rules stay on the resource.
**Task semantics on top of a generic core**

Tasks, comments, claims and the DAG are just types plus reconcilers; none are hardcoded in the API server.

| Feature | Built from generic primitives |
| --- | --- |
| Task | `task` resource; `blockedBy` and `parent` = lists of ids in the body |
| Comment / context | `comment` resources labelled with the task id |
| Claim (lock) | `lease` resource whose id = task id: create succeeds once, 409 if it exists — the core’s id uniqueness is the lock |
| Unclaim | Delete the `lease` |
| Lease TTL | `expireTime` system field on the lease; the core treats an expired lease as absent and its reaper deletes it |
| Ready computation | A reconciler watches tasks and leases and maintains a `ready=true` label |
| `next` | List `task` with selector `ready=true` |
| `next --claim` | `next` then create `lease`; on 409, take the next candidate |

The agent CLI commands (`create`, `claim`, `next`, ...) become thin shortcuts over generic verbs, the way `kubectl run` wraps `kubectl create`.

**Change events, informers and operators**

Every CRUD call on any resource is persisted and then published as a change event. Any client can keep a long-running informer on that stream; clients that run as part of the system act as operators, the plugin mechanism of taskplan.

- Persist and publish atomically (transactional outbox): no event without a committed write, no committed write without an event.
- Event = `{event: ADDED|MODIFIED|DELETED, type, plan, id, version, object}`; `object` = full document after the change (last state for DELETED).
- A global, monotonic `version` (like the etcd revision) orders all events and doubles as the resource’s optimistic-concurrency token.
- Watch endpoint: `GET /plans/{plan}/{type}?watch=true&labelSelector=&sinceVersion=N`, plus a cross-plan `GET /watch?types=` for operators; streamed as NDJSON or SSE.
- Retention window with compaction; a watch from a compacted version returns 410 Gone.
- Delivery is at-least-once and ordered per resource.

**Informer contract (client-go analogy)**

1. List the resources, note the returned `version`.
2. Fill a local cache.
3. Watch from that `version`, apply events to the cache.
4. On disconnect, resume from the last seen `version`; on 410 Gone, relist.

**Operators**

- An operator = informer + reconcile loop that writes back only through the public CRUD API, using `version` for conflict detection. The core never calls operators.
- Reconcile is level-based and idempotent: it acts on current state, not on single events, so duplicate or missed events are harmless.
- Built-in operators shipped with the server: ready-label maintenance, DAG validation (dangling ids left by deletes, backstop for cycles), webhook dispatch. Lease expiry is not an operator: it is the core `expireTime` primitive.
- Third-party plugins are operators too: new types + their reconcilers, no server change.
- The web UI and agents can run informers for live updates instead of polling.

**Admission hooks**

The core knows nothing about types, so type-specific rules that must hold at write time (holder checks, required fields, reference visibility) are enforced by admission hooks, the Kubernetes admission webhook / ValidatingAdmissionPolicy analogue. Hooks are themselves resources (`admission-hook`), so rules are added without server changes.

Admission chain, on every create, update, patch and delete:

1. Authentication, then authorization (RBAC).
2. Mutating hooks, in `order`: may patch the incoming object (defaults, normalisation, derived labels).
3. Schema validation against the type’s JSON Schema, when the type declares one (skipped for schemaless types).
4. Validating hooks, all of them: any rejection fails the write.
5. Persist, publish the change event.

| Field | Required | Notes |
| --- | --- | --- |
| `id` | yes | e.g. `task-holder-check` |
| `mode` | yes | `mutating` or `validating` |
| `match.types` | yes | Types the hook applies to, e.g. `[task]` |
| `match.verbs` | no | `create`, `update`, `patch`, `delete`; default all writes |
| `match.labelSelector` | no | Restrict to labelled objects |
| `expression` | one of | In-process rule (CEL), e.g. `object.status != 'completed' \|\| has(object.closeReason)` |
| `webhook` | one of | `url`, `caBundle`, `timeout` (default 2 s, max 10 s): external HTTP call |
| `builtin` | one of | Name of a hook shipped with the server |
| `message` | no | Error text returned on rejection |
| `order` | no | Mutating hooks only; ascending |
| `failurePolicy` | yes | `fail` (reject the write if the hook errors or times out) or `ignore` |

**Scope**

- A hook belongs to a plan and applies to writes in that plan and all its sub-plans, following plan inheritance: a hook in `a` guards `a.b.c`; a hook in `a.b` never applies to `a`.
- Server-wide hooks live in the root plan.
- Writes to `admission-hook` resources are never subject to hooks (no lock-out); a break-glass admin role can always delete a hook.

**Webhook contract**

- Request: `{uid, verb, type, plan, id, user, object, oldObject, dryRun}`.
- Response: `{uid, allowed, code, message}`, plus `patch` (JSON Patch) for mutating hooks.
- Hooks must be side-effect free and idempotent: the same request can be sent twice, and a `dryRun` write runs the chain without persisting.

**Built-in hooks shipped with the server**

| Hook | Rule |
| --- | --- |
| `task-holder-check` | Status changes and `close` on a claimed task only by the lease holder |
| `reference-visibility` | `parent`, `blockedBy`, `workspace` references must point to the same plan or an ancestor |
| `dag-cycle-check` | `parent` and `blockedBy` must point to existing, visible tasks and must not close a cycle (422) |
| `privileged-fields` | Only principals with a dedicated permission may set `preprompt` and `contextCommands` |
| `binding-owner` | Only the scheduler may set `task.workspace` |
| `workspace-usage` | At most one read-write run in `usage` |
| `close-reason` | `completed` / `canceled` require `closeReason` |

`task-output-required` (built-in): moving a task to `completed` or `canceled` requires `outputSummary` and `outputFiles`.

Guideline: a rule that must never be violated, even briefly, is an admission hook; a rule that can be repaired after the fact (dangling references after deletes) is an operator. Cycles are prevented at write time by `dag-cycle-check`; the DAG validator operator only catches what writes cannot prevent.

Open points:

- [x] Optional JSON Schema per registered type, or fully schemaless?

  Decided: a JSON Schema (draft 2020-12) is optional per type. When a type declares one, the core validates the body on every create, replace and on the merged result of a merge-patch, and rejects violations with 422. The schema covers the body only: system envelope fields (`type`, `plan`, `id`, `version`, times, `createdBy`, `labels`, ...) are never part of it. All built-in types ship a schema. Rejected: fully schemaless (required fields such as `title` and enums such as `status` would each need a hook), mandatory schemas (blocks quick experiments with new types).
- [x] Reference integrity: the core cannot know `blockedBy` is a reference, so dangling ids and cycles are caught by a reconciler (eventually) or a validating hook (synchronously)?

  Decided: both, with distinct jobs. Synchronously, the built-in validating hook `dag-cycle-check` (on `task` create, replace and patch) rejects with 422 any write whose `parent` or `blockedBy` names a task that does not exist or is not visible from the task's plan (`reason: dangling-reference`), or that would close a cycle (see cycle detection below). Deletes are not blocked by references: deleting a blocker or a parent leaves dangling ids behind, which the built-in DAG validator operator detects and reports by labelling the referencing task `dagError=dangling` (removed once the reference is fixed); the ready operator treats a dangling blocker as still open, so the task never becomes ready by accident. Rejected: operator only (the baseline says MUST reject, and agents would build on a broken DAG until the next reconcile); blocking deletes of referenced tasks (one forgotten edge would make tasks undeletable; garbage collection is specified in D3).
- [x] Cross-plan references allowed?

  Decided: allowed only to the same plan or an ancestor, never to a descendant, sibling or another root plan (see Built-in type: plan, visibility rules), enforced synchronously by the built-in `reference-visibility` hook. Rejected: arbitrary cross-plan references (would break the isolation that plans exist for).
- [ ] Operator packaging: in-process plugin (same JVM/process) vs separate process, both on the same watch API? Leader election when an operator runs with several replicas?
- [ ] The Architecture endpoint table and MCP tool list must move to generic `/plans/{plan}/{type}/{id}` paths.
- [ ] Expression language for in-process hooks: CEL (Kubernetes ValidatingAdmissionPolicy precedent) vs JSONata vs a JavaScript sandbox?
- [x] Cycle detection on `blockedBy`: synchronous hook (needs a graph query on each write) or operator only?

  Decided: synchronous, in `dag-cycle-check`, for `blockedBy` and `parent` separately (each graph must stay acyclic). The hook needs no storage graph query: the server keeps an in-memory index of task edges, updated on every committed task write, and a new edge `A → B` is rejected if `A` is reachable from `B` (422, `reason: cycle`, the cycle path in the error details). Being a built-in, the hook runs inside the serialized write section, so two concurrent writes cannot each add half of a cycle. The DAG validator operator still checks for cycles as a backstop (e.g. after a restore or an import) and labels the tasks involved `dagError=cycle`. Rejected: operator only (a cycle would be visible, and could deadlock the ready computation, until the next reconcile).

## Architecture

taskplan is client-server: a single `taskplan` executable is the only client, a thin wrapper over a pure REST/JSON HTTP API. All logic lives on the server.

**Client rules**

- One binary for every shell command; no local database, cache, git sync or embedded storage.
- Each command = one HTTP call (two at most), JSON request body, JSON response.
- stdout = the response body as returned by the API; no client-side reformatting beyond `--pretty` indentation.
- Errors = the API’s JSON error body on stdout, exit code derived from HTTP status.
- Config: server URL, token, agent name via env (`TASKPLAN_URL`, `TASKPLAN_TOKEN`, `TASKPLAN_AGENT`) or config file.

**Server owns**

- DAG integrity: cycle detection, hierarchy, cross-container links.
- Ready computation for `next`, ordering, and the atomic claim of each candidate (lease create). `next --claim` is a client loop over these (see Claim semantics), not a server endpoint.
- Claim leases: compare-and-set, TTL expiry, holder checks.
- Audit log, auth, permissions, webhooks.

**Command to endpoint mapping**

| Command | Method + path | Success | Conflict cases |
| --- | --- | --- | --- |
| `create` | `POST /tasks` | 201 | 422 cycle in `--blocked-by` |
| `update` (fields) | `PATCH /tasks/{id}` | 200 | 409 claimed by another agent |
| `update --comment` | `POST /tasks/{id}/comments` | 201 | — |
| `update --context` | `POST /tasks/{id}/context` | 201 | — |
| `close` | `POST /tasks/{id}/close` | 200 | 409 claimed by another agent |
| `show` | `GET /tasks/{id}?include=comments,context,deps` | 200 | 404 |
| `claim` | `POST /tasks/{id}/claim` | 200 | 409 already claimed |
| `unclaim` | `DELETE /tasks/{id}/claim` | 200 | 409 not the holder |
| `next` | `GET /tasks/ready?limit=&label=&type=` | 200 | — |
| `next --claim` | `GET /tasks/ready`, then `POST /tasks/{id}/claim` per candidate (client loop) | 200 | 204 nothing ready |

**Exit codes**

| HTTP status | Exit code | Meaning for the agent |
| --- | --- | --- |
| 2xx | 0 | Success |
| 204 on `next --claim` | 2 | Nothing ready |
| 409 | 3 | Conflict: retry `next` |
| 404 | 4 | Unknown task |
| 400 / 422 | 5 | Invalid input |
| 401 / 403 | 6 | Auth |
| 5xx or network error | 7 | Server unavailable: retry later |

The API is the contract: any other client (web UI, MCP server, scripts) calls the same endpoints, and an OpenAPI spec is the source of truth.

**API versioning and compatibility**

Decided (Dec 21, 2026): one global version prefix for the whole REST API.

| Concern | Rule |
| --- | --- |
| Base path | Every REST endpoint lives under `/api/v1`. Paths in this document are relative to it: `/plans/{plan}/{type}/{id}` means `/api/v1/plans/{plan}/{type}/{id}`, `/watch` means `/api/v1/watch` |
| Outside the base path | `/mcp` (MCP endpoint), `/` (web UI), `/actuator/*` (health and metrics, operations only) |
| OpenAPI | Served at `/api/v1/openapi.json`, regenerated whenever a type is registered or changed |
| Discovery | `GET /api/v1/info` returns the server version, the supported API versions, e.g. `apiVersions: ["v1"]`, and the id clock: `timezone` (e.g. `UTC`) and `today` (e.g. `2026-12-19`), which the CLI uses to expand short ids |
| Type schemas | Additive changes only within v1: new optional fields, new types. Removing or renaming a field, making it required or changing its meaning is a breaking change. No multi-version types and no conversion webhooks in v1: a breaking change to a type means a new type name or a new API version |
| Breaking API change | Ships as `/api/v2`, served alongside `/api/v1` for at least 6 months |
| Deprecation | Deprecated endpoints and fields are marked in OpenAPI and answered with `Deprecation` and `Sunset` response headers before removal |
| Client obligations | Clients ignore unknown fields and unknown watch event types, so additive changes never break them |

Rejected: Kubernetes-style `/apis/{group}/{version}` paths (API groups add little while all types share one generic core), and versions per type (conversion cost with no v1 need).

**Web interface**

The server ships a web UI for humans: an Angular single-page app served by the server itself, calling the same public REST API as the CLI (no private endpoints).

| View | Library | Content |
| --- | --- | --- |
| Task grid | AG Grid Community | Filter and sort by any field, in the browser; inline edit of status, priority, assignee, labels |
| Board | Angular | Columns per status category; drag to change status |
| DAG view | dagre (layout) | Blocking and parent/child graph; ready, claimed and closed tasks colour-coded; click-through to detail |
| Task detail | Angular | Fields, comments, appended context, dependencies, activity log, current claim and lease expiry |
| Dashboards | Apache ECharts | Throughput, open vs closed over time, ready-queue size, claim duration per agent |
| Agents | AG Grid Community | Active agents, held claims, expired leases |

UI-driven requirements on the API:

- Graph endpoint returning nodes + edges for a container or a subtree (`GET /graph?root=&depth=`).
- Aggregation endpoints for dashboards (counts by status/period), so charts never page through all tasks.
- Paged list plus watch, so the browser can load a whole plan once and keep it live; grids then filter and sort locally.

**MCP interface**

The server also exposes every REST endpoint as an MCP tool, so agents can use taskplan either through the shell CLI or natively through MCP.

- Built into the server process, Streamable HTTP transport at `/mcp`; no separate MCP deployment.
- One tool per REST operation, generated from the OpenAPI spec so REST and MCP never drift.
- Tool input = the endpoint’s JSON request schema; tool result = the same JSON response body.
- Same auth as REST (bearer token) and same permission checks; agent identity taken from the token or an `agent` argument.
- Errors map to MCP tool errors carrying the API’s JSON error body and HTTP status.

| MCP tool | REST endpoint |
| --- | --- |
| `create_task` | `POST /tasks` |
| `update_task` | `PATCH /tasks/{id}` |
| `add_comment` | `POST /tasks/{id}/comments` |
| `add_context` | `POST /tasks/{id}/context` |
| `close_task` | `POST /tasks/{id}/close` |
| `get_task` | `GET /tasks/{id}` |
| `claim_task` | `POST /tasks/{id}/claim` |
| `unclaim_task` | `DELETE /tasks/{id}/claim` |
| `list_ready` | `GET /tasks/ready` |
| `claim_next` | client loop: `GET /tasks/ready`, then `POST /tasks/{id}/claim` per candidate |
| `get_graph` | `GET /graph` |
| `search_tasks` | `GET /tasks` (filters, paging) |

Open points:

- [ ] Expose tasks as MCP resources (`taskplan://task/{id}`) in addition to tools?
- [ ] Expose admin and dashboard endpoints over MCP, or only the agent-facing subset by default?
- [ ] Provide `taskplan mcp` as a stdio bridge for clients without HTTP transport?

## Data model and storage

A small set of built-in resource types defines the system; all other types are registered on top. Built-in types listed so far: `plan`, `type`, `task` and `workspace` (detailed below); others to follow.

### Built-in type: plan

A plan is the isolation unit, like a Kubernetes namespace or a git branch: objects in one plan never see objects of an isolated plan. Unlike namespaces, plans nest, and visibility flows from parent to child only.

**Naming**

- Plan id = dotted path: `a`, `a.b`, `a.b.c`; the parent of `a.b.c` is `a.b`, its grandparent `a`.
- A plan is itself a resource of type `plan`; every other resource belongs to exactly one plan.

**Visibility rules**

*Diagram: A sub-plan sees its ancestors, never its siblings or children (plan visibility · 4 plans, seen from a.b.c)*

| From an object in | Can see / reference | Cannot see / reference |
| --- | --- | --- |
| `a.b.c` | `a.b.c`, `a.b`, `a` (itself and all ancestors) | Any other plan |
| `a.b` | `a.b`, `a` | `a.b.c` (child), `a.d` (sibling) |
| `a` | `a` | `a.b`, `a.b.c` (too specific), any other root plan |

- Inheritance is upward only: a child sees everything in its ancestors; a parent never sees its descendants; siblings and cousins never see each other.
- A reference from an object in plan P to an object in plan Q is valid only if Q is P or an ancestor of P.
- Listing or watching in `a.b.c` returns its own objects plus the inherited objects of `a.b` and `a` (`?inherit=false` for its own objects only).
- Inherited objects are read only from a descendant plan: writes go through the owning plan's path. Type + id is unique across the plan tree (no shadowing).

The plan hierarchy is the one piece of semantics the core must enforce itself: visibility and reference rules must hold on every read and write, so they cannot be left to an operator. Plans are not an access-control boundary: permissions are global (see Security and permissions).

Open points:

- [x] Shadowing: may `a.b` create an object with the same type + id as one in `a`, overriding it for `a.b` and below (git-branch copy-on-write)? If yes, reference resolution = nearest plan first.

  Decided: no shadowing in v1. For every type, type + id is unique across the whole plan tree of a root plan: creating in `a.b` an object whose type + id already exists in an ancestor or a descendant returns 409, like any duplicate. Day-based ids are already globally unique (see Id scheme), so this only constrains name-id types (`workspace`, `role`, ...); a reference therefore always resolves to at most one object and never needs nearest-plan resolution. Rejected: copy-on-write shadowing (ambiguous references, inherited listings with duplicates, hard to explain; can be added later as an explicit `override` feature without breaking v1 data).
- [x] Can a child plan modify an inherited object, or only read it (writes stay in the owning plan)?

  Decided: read only. An object is always written (replace, merge-patch, delete) through its own plan path. A write addressed to `a.b.c` for an object owned by `a` is rejected with 409 (`reason: inherited-object`, the owning plan in the error details) so the client can retry on the right path; an id not visible from the addressed plan returns 404. Reads (`get`, `list`, `watch`) through a descendant path return inherited objects unchanged, with their own `plan` field. Rejected: writes through any descendant path (one object would have many write paths, and admission hooks of the descendant plan would guard objects of the ancestor).
- [x] Inherited listing on by default, or opt-in (`?inherit=true`)?

  Decided: on by default, matching the visibility rules; `?inherit=false` lists or watches only the addressed plan's own objects. Each returned object carries its `plan` field, so clients can tell own from inherited objects. Rejected: opt-in (the default view would hide visible objects, e.g. tasks of a parent plan that a sub-plan's tasks are blocked by).
- [x] Plan deletion: forbidden while sub-plans exist, or cascading?

  Decided: deleting a plan that still has sub-plans or resources returns 409, unless `?cascade=true` is given, which needs the `admin` role and deletes the whole subtree (sub-plans and all their resources). The ordering, finalizers and how dependent objects are cleaned up are specified with garbage collection (D3). Rejected: always cascading (one mistyped command wipes a project tree), never cascading (deleting a large tree by hand is impractical).
- [x] Permissions granted on a plan inherited by its sub-plans?

  Decided: moot: permissions are global, never granted per plan (see Security and permissions).
- [x] Plan moves / renames: allowed, given that ids embed the path?

  Decided: not supported in v1. The plan path is part of every resource's identity and REST path, and references written by clients and agents would silently break. Moving work means creating it in the new plan (an export / import tool can come later). Rejected: renames that rewrite every contained resource and reference (a large, non-atomic operation for little v1 value).

### Built-in type: type

A `type` resource registers a resource type at runtime, without a server change: the CRD analogue. The core reads the registry on startup and on every change of a `type` resource, and then serves the new type through the generic verbs and REST path `/plans/{plan}/{type}`.

**Fields**

| Field | Required | Notes |
| --- | --- | --- |
| `id` | yes | The type name: lowercase, `[a-z][a-z0-9-]{0,62}`, immutable. Unique across all types |
| `schema` | no | JSON Schema 2020-12 for the body (see the schema decision). Absent means schemaless |
| `idStrategy` | yes | `day` (server-generated `yyyy-mm-dd:N`) or `name` (client-provided id matching the type's `idPattern`, default `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`) |
| `scope` | yes | `plan` (default in examples): resources belong to one plan and its sub-plans. `root`: resources live only in the server root plan and are visible server-wide, like `role` |
| `indexedFields` | no | Body field paths usable in `fieldSelector` and `sort`, e.g. `status`, `priority`, `parent`; a path ending in `[]` indexes list membership, e.g. `blockedBy[]` |
| `textFields` | no | Body fields searched by full-text search, e.g. `title`, `spec` |
| `printerColumns` | no | `{name, jsonPath, type}` with `type` one of `string`, `integer`, `number`, `boolean`, `date`; used by the CLI table output and the UI generic grid |
| `references` | no | `{field, targetType, many}`: body fields that hold ids of other resources, so the graph, the reference-visibility hook and garbage collection know them |
| `builtin` | server | `true` for types shipped with the server; set by the server only, and such types are not deletable |

The `type` resources live in the server root plan (the top of the plan tree, which is the only place server-wide types, roles and hooks are defined).

**Example: the built-in task type**

```json
{
  "type": "type",
  "plan": "root",
  "id": "task",
  "builtin": true,
  "idStrategy": "day",
  "scope": "plan",
  "schema": { "$ref": "urn:taskplan:schema:task" },
  "indexedFields": ["status", "priority", "parent", "blockedBy[]", "workspace"],
  "textFields": ["title", "spec"],
  "printerColumns": [
    { "name": "ID", "jsonPath": "$.id", "type": "string" },
    { "name": "STATUS", "jsonPath": "$.status", "type": "string" },
    { "name": "PRIORITY", "jsonPath": "$.priority", "type": "integer" },
    { "name": "TITLE", "jsonPath": "$.title", "type": "string" }
  ],
  "references": [
    { "field": "parent", "targetType": "task", "many": false },
    { "field": "blockedBy", "targetType": "task", "many": true }
  ]
}
```

**Lifecycle rules**

- Registration: a `type` create in the root plan is validated: the name pattern, a valid JSON Schema (when present), every `indexedFields`, `textFields`, `printerColumns` and `references` path must exist in that schema when the type has one, and every `targetType` must be an existing type. Invalid registrations return 422. Because the registry is a resource, it is itself subject to the generic write rules (`version`, admission, audit).
- Update: `idStrategy`, `scope` and the name are immutable. The schema changes additively only (new optional fields, new types; removing, renaming, requiring or re-meaning a field is a breaking change and needs a new type name, see API versioning). Adding an index is allowed and builds it in the background; removing one is allowed and drops it.
- Deletion: forbidden (409) while resources of the type exist; a built-in type is never deletable. Deleting an empty custom type removes it from the registry.
- Versioning: a type has no version of its own in v1; compatibility is governed by the additive-only rule above.

### Built-in type: task

The task is the fundamental resource: the unit of work that agents claim, execute and close. It covers what other tools call a bead, TODO, issue (Jira, GitHub), step, work item or job.

A task stays flat and small: the system envelope plus a handful of body fields. Everything else (comments, claims, extra metadata) lives in labels or in separate resource types.

A few fields are mandatory; most are optional.

| Field | Required | Set by | Notes |
| --- | --- | --- | --- |
| `id` | yes | server | Globally unique, day-based (see Id scheme) |
| `title` | yes | client | Single line |
| `spec` | yes | client | Markdown: what to do, acceptance criteria |
| `status` | yes | client / operators | One of the five categories: `backlog`, `unstarted`, `started`, `completed`, `canceled` |
| `createdTime` | yes | server | UTC |
| `updatedTime` | yes | server | UTC |
| `preprompt` | yes | client | Instructions prepended to the agent’s prompt when it executes the task |
| `contextCommands` | yes | client | Shell commands the agent runs to gather context before starting (may be an empty list) |
| `outputSummary` | yes, when the task ends | agent / runner | Markdown summary of what was done, decisions, follow-ups; on `canceled`, why |
| `outputFiles` | yes, when the task ends | agent / runner | Files modified, as paths relative to the repository root (may be an empty list) |
| `closeReason` | no | client | Set on `completed` / `canceled`: `done`, `wontdo`, `duplicate` |
| `kind` | no | client | `bug`, `feature`, `task`, `epic`, ... (free string) |
| `priority` | no | client | 0 (highest) to 4 |
| `size` | no | client | T-shirt size `XS`, `S`, `M`, `L`, `XL` (string) or story points (non-negative number) |
| `estimatedDuration` | no | client | ISO 8601 duration, e.g. `PT2H` |
| `estimatedDifficulty` | no | client | Integer 1 (trivial) to 5 (very hard) |
| `parent` | no | client | Task id; hierarchy |
| `blockedBy` | no | client | List of task ids; the DAG edges |

`outputSummary` and `outputFiles` are absent while the task is open and mandatory once it moves to `completed` or `canceled`; the `task-output-required` admission hook rejects the transition otherwise. Dependent tasks read them through `contextCommands` (e.g. `taskplan show <blocker-id>`), which makes them the hand-off between agents.

**Context query: outputs of preceding tasks**

An agent starting a task can fetch, in one call, all its preceding tasks with their outputs: the transitive `blockedBy` predecessors, optionally the `parent` chain.

- CLI: `taskplan context <id> [--depth N|all] [--with-parents] [--status completed|all] [--max-chars N]`.
- REST: `GET /plans/{plan}/task/{id}/context?depth=&parents=&status=&maxChars=`; MCP tool `get_task_context`.
- Default: all upstream predecessors (`depth=all`), completed ones only, parents excluded.

Response (JSON):

| Part | Content |
| --- | --- |
| `predecessors` | Ordered oldest first (topological order): `id`, `title`, `status`, `closeReason`, `depth` (1 = direct blocker), `outputSummary`, `outputFiles` |
| `parents` | Same fields for the parent chain, if requested |
| `pending` | Predecessors not yet completed (id, title, status), so the agent sees what is still missing |
| `files` | Union of all `outputFiles`, each with the task ids that modified it |
| `truncated` | `true` when `maxChars` forced shortening; oldest and deepest summaries are cut first |

Served from the DAG index of the ready operator (in-memory, no graph query on storage); predecessors are always in the same plan or an ancestor, so visibility rules hold. Typical use: `contextCommands: ["taskplan context <self-id>"]`.

Not task fields, by design:

- Assignee / owner: the current `lease` holder (claim).
- Comments and appended context: `comment` resources referencing the task.
- Due dates, components and other metadata: labels or extension fields.

References in `parent` and `blockedBy` follow plan visibility: they may point to tasks in the same plan or an ancestor plan, never a child or sibling plan.

```json
{
  "type": "task",
  "plan": "proj.feature-x",
  "id": "2026-12-19:123",
  "version": 1042,
  "createdTime": "2026-12-19T09:00:00Z",
  "updatedTime": "2026-12-19T09:15:00Z",
  "labels": { "area": "api", "ready": "true" },
  "title": "Add lease renewal to the claim CLI",
  "spec": "Renew a held `lease` by merge-patching `ttl` with `If-Match`. Done when a renewed lease outlives its previous expiry and a stale holder gets 409.",
  "status": "unstarted",
  "preprompt": "You are working on the taskplan server, Java 21, Spring Boot.",
  "contextCommands": ["taskplan show 2026-12-18:40", "git log -5 --oneline"],
  "kind": "feature",
  "priority": 1,
  "size": "S",
  "estimatedDuration": "PT2H",
  "estimatedDifficulty": 2,
  "parent": "2026-12-18:40",
  "blockedBy": ["2026-12-19:97"]
}
```

**Id scheme**

Ids are auto-incremented integers that restart every day: the canonical id is `yyyy-mm-dd:N`, issued atomically by a single server-wide generator per day, shared by all plans and all day-id types. An id is therefore globally unique: a reference never needs a plan qualifier, and no plan inheritance can make it ambiguous. Short forms are resolved relative to today.

| Created on (today = 2026-12-19) | Canonical id | Short display / input |
| --- | --- | --- |
| Today | `2026-12-19:123` | `:123` or `123` |
| Yesterday | `2026-12-18:40` | `d-1:40` |
| N days ago | `2026-12-12:7` | `d-7:7` |
| Same month | `2026-12-05:12` | `05:12` |
| Same year | `2026-03-05:12` | `03-05:12` |
| Other year | `2025-12-05:12` | `2025-12-05:12` (no short form) |

Rules:

- Storage, API responses, events and every reference (`parent`, `blockedBy`) always use the canonical form: `:123` changes meaning tomorrow, so it must never be persisted.
- Short forms are accepted as CLI and UI input and shown in the UI; the CLI expands them to canonical before calling the API.
- `:` is safe unquoted in shells and valid in URL path segments, so REST paths use the canonical id as is: `/plans/{plan}/task/2026-12-19:123`.
- `05:12` (same month) can be misread as a time of day; the UI may prefer `d-14:12` for recent days.

Open points:

- [x] Day boundary for id counters: UTC or a configured server timezone (e.g. Europe/Paris)?

  Decided: a server setting (`taskplan.ids.timezone`, an IANA zone name), default `UTC`. The day of an id is the server's current date in that zone at creation time; clients never compute it. `GET /api/v1/info` returns `timezone` and `today`, and the CLI expands short forms against that `today`, not its local clock. Counters are persisted per day key, so changing the setting never reissues an id (at worst a day key is shorter or longer than 24 h once). Rejected: UTC only (a team in Europe/Paris or further east would see the day change in mid-morning or afternoon); client-side timezones (two agents would expand `:123` differently).
- [x] Unknown extra body fields: accepted as extensions, or rejected unless declared?

  Decided: accepted by default. Schemas use `additionalProperties: true` unless the type opts into strict mode with `additionalProperties: false`; built-in types, `task` included, stay open so extension fields work without a schema change. Unknown fields are stored and returned unchanged. Rejected: strict by default (every extension would need a type change).
- [x] Custom status names per plan mapped to the five categories, or categories only?

  Decided: categories only in v1. The task `status` field takes exactly `backlog`, `unstarted`, `started`, `completed` or `canceled`; the Workflow section states this scope. Custom status names are a later extension: an optional `statusName` field validated against a per-plan workflow resource that maps names to categories, added without changing the category semantics. Rejected: configurable names per container in v1 (every consumer of status, including the ready query, reports and imports, would have to resolve per-plan workflows, which the generic core does not need).
- [x] `blockedBy` stored on the task (one write) versus separate `link` resources (typed edges: blocks, relates, duplicates)?

  Decided: on the task. `blockedBy` and `parent` are body fields, written in the same call as the task, guarded by the same `version` and checked synchronously by `dag-cycle-check`; any further v1 relations are list fields on the task as well (the relation set is decided with C6). Reverse directions (blocks, children) are computed by the server from its edge index and never stored. Rejected: separate `link` resources (two or more writes per task with no transaction across them, a second resource to watch and garbage-collect, and the cycle check would span types).

### Built-in type: workspace

A workspace (also: worktree, checkout, working directory) is a long-lived, prepared view of a project repository on a host: a git clone with its submodules, possibly a partial (sparse) checkout of a monorepo. Like a Kubernetes node, it is served by a runner, the kubelet analogue, which launches containers, shell commands, LLM prompts or workflows in it.

Preparing a workspace (clone, submodules, sparse checkout, dependency caches) is too costly to repeat for each short task, so workspaces are created once, cleaned between tasks and reused, like a warm pool.

**Runner (kubelet analogue), started with taskplan runner**

- Registers its `workspace` resource at startup, using its own API token.
- Heartbeats by renewing a `lease` named after the workspace (like the Kubernetes node lease).
- Runs an informer on tasks bound to this workspace; claims them, executes them, reports progress and results through the public API.
- Uses only the REST API and watch stream, like any operator.

| Field | Required | Set by | Notes |
| --- | --- | --- | --- |
| `id` | yes | runner | Stable name, e.g. `host/repo/slot-1` |
| `host` | yes | runner | Machine running the runner |
| `path` | yes | runner | Working directory on the host |
| `repository` | yes | admin / runner | Git remote URL |
| `baseRef` | yes | admin | Branch or commit the workspace is reset to between tasks |
| `submodules` | no | admin | Submodules to init, or `all` |
| `sparsePaths` | no | admin | Monorepo subset for sparse checkout |
| `labels` | no | runner / admin | Capabilities: `os`, `arch`, `gpu`, installed tools |
| `executors` | yes | runner | Supported launch modes: `shell`, `container`, `prompt`, `workflow` |
| `phase` | yes | runner / operators | See lifecycle below |
| `usage` | no | runner | Active runs: at most one read-write run id, any number of read-only run ids; writer set while `busy` |
| `lastHeartbeatTime` | yes | runner | Mirrors the workspace lease |

**Lifecycle and reuse**

| Phase | Meaning | Next |
| --- | --- | --- |
| `provisioning` | Clone, submodule init, sparse checkout, caches warm-up | `idle`, or `broken` on failure |
| `idle` | Clean, at `baseRef`, available for a task | `busy` |
| `busy` | Bound to one task; executions run in it | `cleaning` |
| `cleaning` | Reset for reuse: `git reset --hard`, `git clean -fdx` (keeping declared caches), fetch, checkout `baseRef`, `git submodule update` | `idle`, or `broken` if the tree cannot be restored |
| `draining` | No new tasks; finishes the current one, then removed | deleted |
| `broken` | Cleanup or provisioning failed; needs reprovisioning | `provisioning` or deleted |

- At most one read-write run at a time per workspace (read-only runs may share it, see taskrun); parallelism = several workspaces (slots) on the same host for the same repository.
- Cleanup is cheap relative to a fresh clone; full reprovisioning only on `broken` or a configuration change (`repository`, `sparsePaths`, `submodules`).

**Scheduling (pod-to-node analogy)**

- A task may declare requirements, e.g. `workspaceSelector: {os: linux, repo: taskplan}` (optional task field).
- A scheduler operator binds a ready task to a matching workspace in phase idle, like `pod.spec.nodeName`; or a runner pulls work itself with `next --claim` filtered on its labels.
- Workspace lease expires → operator marks it `broken` → its task leases are released → tasks become ready again elsewhere.
- `draining`: no new bindings; running executions finish.

Open points:

- [ ] Scope: workspaces global (like nodes, cluster-scoped) or owned by a plan and visible to its sub-plans?
- [ ] Push (scheduler binds) vs pull (runner claims with `next --claim`) as the default model; support both?
- [ ] Separate `run` / `execution` resource (pod analogue) recording each attempt: workspace, executor, start/end, exit code, logs location?
- [ ] Runner name and packaging: decided, `runner`, shipped in the same binary as `taskplan runner`.
- [ ] Isolation of executions on a shared workspace (container per task, worktree per task)?
- [ ] Task-to-workspace matching on repository + `sparsePaths` (task needs paths covered by the workspace checkout)?
- [ ] Cleanup policy: which ignored paths survive (build caches, `node_modules`, `.m2`), and max reuse count before forced reprovision?
- [ ] Keep task work after cleanup: push a branch per task before reset, or archive the diff as a task resource?
- [ ] Separate `host` resource (the machine, true node analogue) owning several workspaces?

### Built-in type: workspace-pool

A workspace-pool is the factory for workspaces: it holds the template every workspace is provisioned from and the scaling rules, like an AKS node pool or a Karpenter NodePool. A pool operator reconciles the actual workspaces against it.

| Field | Required | Notes |
| --- | --- | --- |
| `id` | yes | e.g. `taskplan-backend` |
| `template.repository` | yes | Git remote URL |
| `template.baseRef` | yes | Reset target between tasks |
| `template.submodules` | no | List or `all` |
| `template.sparsePaths` | no | Monorepo subset |
| `template.setupCommands` | no | Run once after clone (dependency fetch, build warm-up) |
| `template.cachePaths` | no | Ignored paths kept across cleanups (`.m2`, `node_modules`, build output) |
| `template.labels` / `executors` | no | Copied to each workspace |
| `hostSelector` | no | Labels of hosts allowed to run workspaces of this pool |
| `min` / `max` | yes | Bounds on total workspaces |
| `minIdle` | no | Warm workspaces kept ready for instant binding |
| `idleTimeout` | no | Idle workspaces above `min` are deleted after this duration |
| `maxReuses` | no | Forced reprovision after N tasks |

**Pool operator**

- Idle < `minIdle` and total < `max` → create a workspace (phase `provisioning`) on a matching host.
- Idle above `minIdle` for longer than `idleTimeout` and total > `min` → set `draining`, then delete.
- Template change → existing workspaces drained and replaced progressively (rolling update, like a Deployment).
- Each workspace is labelled `pool=<id>`; tasks can target a pool with `workspaceSelector: {pool: <id>}`.

Open points:

- [x] Split the template into a separate `workspace-class`?

  Decided: no. The pool embeds `template`. A `classRef` alternative may be added later as a non-breaking change if several pools need to share one checkout definition.

### Built-in type: taskrun

A taskrun is one execution launched on a workspace: a non-interactive agent (e.g. Claude with a prompt), a shell script, a container or a workflow. It is the pod-on-a-node analogue (Tekton’s TaskRun is the closest Kubernetes precedent). A task can have several taskruns: retries, review passes, read-only analyses.

| Field | Required | Notes |
| --- | --- | --- |
| `id` | yes | Day-based id, like tasks |
| `task` | no | Task id this run works on (absent for ad-hoc runs) |
| `workspace` | yes | Workspace id; bound at creation or by the scheduler |
| `executor` | yes | `prompt`, `shell`, `container`, `workflow` |
| `command` | yes | Prompt text, script, image + args, or workflow ref |
| `access` | yes | `readWrite` or `readOnly` |
| `phase` | yes | `pending`, `running`, `succeeded`, `failed`, `canceled` |
| `agent` | no | Identity of the launching agent / runner |
| `startTime` / `endTime` | no | Set by the runner |
| `exitCode` | no | Set on completion |
| `outputRef` | no | Logs, transcript, diff or branch produced |

**Workspace access (reader-writer lock)**

| Running on the workspace | New `readWrite` run | New `readOnly` run |
| --- | --- | --- |
| Nothing | Admitted | Admitted |
| Read-only runs only | Waits | Admitted |
| One read-write run | Waits | Waits |

- Admission = update of the workspace `usage` field with optimistic concurrency (`version` check): no extra core feature, two concurrent admissions cannot both win.
- A read-write run sets the workspace to `busy`; when it ends, the workspace goes through `cleaning` before `idle`.
- Read-only runs do not trigger cleaning; they must not modify the tree (enforced by convention, or by a read-only mount for `container` runs).
- Run ends or its runner lease expires → its entry is removed from `usage`.

Open points:

- [x] Resource name?

  Decided: `taskrun`. Rejected: `taskpod`, `run`, `execution`.
- [ ] Allow read-only runs alongside a read-write run (on a snapshot or separate worktree) instead of waiting?
- [ ] Retry policy (max attempts, backoff) on the task or on the run?
- [ ] Where `outputRef` content lives: external storage, git branch, or an `artifact` resource type?

### Scheduler (kube-scheduler analogue)

The scheduler is a built-in operator that assigns ready tasks to workspaces by setting the task’s `workspace` field, like kube-scheduler setting `pod.spec.nodeName`. The runner of that workspace sees the binding, launches the work, monitors it and reports back; the reports close the feedback loop.

Tasks gain two optional fields: `workspaceSelector` (requirements, e.g. `{pool: taskplan-backend, gpu: "true"}`) and `workspace` (the binding, set only by the scheduler).

*Diagram: Runner reports close the scheduling loop (scheduling loop · 4 steps, 1 feedback path)*

Every step is a write or a watch on the API server\
Task ready · label ready=true\
Scheduler binds · sets task.workspace\
Runner launches · starts a taskrun\
Runner monitors · phase, exit, output\
feedback: success unblocks dependants, failure requeues with backoff

**Scheduling cycle**

1. Watch tasks with `ready=true` and no `workspace`, in priority then age order.
2. Filter workspaces: phase `idle`, `usage` free for the requested access, labels match `workspaceSelector`, checkout covers the task’s paths (`sparsePaths`).
3. Score candidates: warm cache / same repository and ref, affinity with the parent task’s last workspace, least-loaded host.
4. Bind: patch the task `workspace` field with the task `version` (optimistic concurrency); on conflict, skip and retry next cycle.
5. No candidate: leave the task pending; the pool operator may scale up on pending demand.

**Runner side**

1. Informer on tasks where `workspace` = its own workspaces.
2. Claim (`lease`), admit in workspace `usage`, create a `taskrun` (`pending` → `running`), launch the executor.
3. Monitor: heartbeat the lease, stream progress and output to the `taskrun`, append comments to the task.
4. On end: set `taskrun` phase and `exitCode`, fill outputFiles from git diff --name-only against baseRef and outputSummary from the agent’s final message, update the task (`completed`, or back to `unstarted` with `workspace` cleared on failure), release lease and `usage`, workspace goes `cleaning` → `idle`.

**Feedback loop**

- Success → task completed → ready operator recomputes dependants → newly ready tasks enter the next cycle.
- Failure → task unbound and requeued with backoff; repeated failures on the same workspace mark it `broken`.
- Runner lease expires → binding cleared, task requeued elsewhere.
- Workspace back to `idle` → new scheduling candidate.

Open points:

- [ ] Name: `scheduler` vs `dispatcher` (avoids confusion with time-based scheduling)?
- [ ] Preemption: may a high-priority task evict a running low-priority read-write run?
- [ ] Pluggable filter/score stages (kube-scheduler framework style) or fixed in v1?
- [ ] Pull mode coexistence: runners using `next --claim` bypass the scheduler; allowed per pool?

## Agent CLI

Agents drive taskplan through seven minimal shell commands. Every command prints JSON on stdout and returns a distinct exit code on conflict, so agents never parse prose.

| Command | Purpose | Key arguments | Returns |
| --- | --- | --- | --- |
| `taskplan create` | Create a task | `--title`, `--desc -` (stdin), `--type`, `--priority`, `--parent <id>`, `--blocked-by <id>...`, `--label` | New task ID |
| `taskplan update <id>` | Append comment or context; change fields | `--comment`, `--context <file\|->`, `--set <field>=<value>`, `--blocked-by <id>` | Updated task |
| `taskplan close <id>` | Close a task | `--reason done\|wontdo\|duplicate`, `--comment` | Closed task + newly unblocked IDs |
| `taskplan show <id>` | Get task details | `--with comments,context,deps` | Full task document |
| `taskplan claim <id>` | Lock a task for one agent | `--agent <name>`, `--ttl <duration>` (default 30 min), `--renew` (extend a lease already held) | Lease (holder, expiry) or conflict |
| `taskplan unclaim <id>` | Release the lock | `--comment` (handoff note) | Task back to Unstarted |
| `taskplan next` | List next available tasks from the DAG | `--limit N`, `--label`, `--type`, `--claim` (atomically claim the first) | Ordered ready tasks |

`close` requires the task outputs: `--summary <markdown|->` (stdin with `-`) and `--files <path>...`, or `--files-from-git` to compute the list from the workspace diff.

`context <id>` returns the outputs of all preceding tasks (see Built-in type: task, Context query).

**Claim semantics**

- Claim = server-side atomic compare-and-set; a second claim on a held task fails with a conflict exit code.
- Claims are leases with a TTL; expired leases release automatically so a crashed agent cannot block the DAG.
- `claim` moves the task to Started; `unclaim` moves it back to Unstarted. The CLI does this with two calls, the core has no claim logic: `claim` creates the lease, then patches `status` to `started`; `unclaim` patches `status` to `unstarted`, then deletes the lease. The lease is held during both status changes, so no other agent can claim the task in between, and if the second call never happens the lease simply expires.
- `claim --renew` is the heartbeat: it extends a lease the caller still holds and leaves the task status alone. No other command renews a lease. An expired lease cannot be renewed (404): claim the task again.
- TTL: 30 minutes by default, capped by the server (24 hours by default); the returned `expireTime` is authoritative.
- `close` works on an unclaimed task. On a claimed task only the holder (or an admin) may close it, and the CLI then deletes the lease.
- Only the holder (or an admin) can `update` status fields or `close` a claimed task; comments stay open to all.

**`next` definition**

- Ready = Unstarted or Backlog, unclaimed (or lease expired), all `blocks` predecessors closed.
- Ordered by priority, then age.
- `next --claim` (CLI and MCP) is a client loop, not a server endpoint: list the ready tasks, shuffle the first K (default 5) to reduce collisions between agents, try to create the lease for each in turn, and on 409 move to the next candidate. Exit code 2 if none could be claimed.
- The lease create is validated on the server: an admission hook re-checks the task's readiness against the DAG index and rejects with 409 if it is no longer ready, which closes the race between listing and claiming.

  Decided: client loop in v1, so the core stays generic and `next --claim` is composed from `list` and `lease create`. Rejected: a server endpoint `POST /tasks/ready/claim` (it would put task-specific ready and claim logic into the core, and the Architecture section named it while Differentiators described the loop).

**Conventions**

- Agent identity via `--agent` or `TASKPLAN_AGENT`; server URL and token via env or config file.
- Output is always JSON (the API response body); indented only with `--pretty`.

Open points:

- [x] Lease renewal: explicit `claim --renew` heartbeat, or renew on every `update`?

  Decided: explicit. `claim <id> --renew` reads the lease, then merge-patches its `ttl` with `If-Match`; the server recomputes `expireTime` from its own clock. The runner renews automatically every TTL/3, so only self-driven agents need the command. Rejected: implicit renewal on every `update` (a second call hidden in each command, and an agent that works for a long time without updating would lose its claim anyway).
- [x] Default TTL value.

  Decided: 30 minutes, with a maximum of 24 hours per claim or renewal, both configurable on the server (`taskplan.lease.defaultTtl`, `taskplan.lease.maxTtl`). A longer `--ttl` is reduced to the maximum rather than rejected. Renewals are not limited in number. Rejected: a TTL of a few minutes (agents without a heartbeat would lose claims in the middle of a build), no maximum (one crashed agent could block a task indefinitely).
- [x] Should `close` require the task to be claimed first?

  Decided: no. Anyone allowed to patch the task may close it while it is unclaimed (humans, triage, duplicates); once it is claimed, `task-holder-check` lets only the holder or an admin close it (409 otherwise). `close` patches the task, then deletes the lease if there is one; a lease left behind by a failed second call expires. Rejected: mandatory claim (extra calls to close a duplicate or an obsolete task, with no added safety), relying on `ownerReferences` to remove the lease (garbage collection follows deletion of the task, not its closing).
- [ ] A crashed agent leaves its task `started` after the lease expires, but Ready only covers Unstarted and Backlog: who makes the task ready again?

## Migration and import

TBD.

## Security and permissions

Access control is global: identities, roles and role bindings apply server-wide, and there is no per-plan security override. Plans isolate data visibility and references, not permissions.

### Identity

| Principal | Authentication | Typical use |
| --- | --- | --- |
| `user` | OIDC / SSO login (Entra ID, Keycloak, ...), bearer token; web UI session. Local users only in local mode | Humans: planners, reviewers, admins |
| `group` | From the identity provider’s group claim | Bind roles to teams instead of individuals |
| `service-account` | API key or signed token issued by the server | AI agents, runners, external operators, CI |
| `system:*` | Internal, not usable from outside | Built-in operators (`system:scheduler`, `system:ready`, ...) |

**API keys**

- Belong to a `service-account`; created through the API, shown once, stored hashed.
- Fields: owner service account, `expireTime`, labels, last-used time. Revoke = delete the key.
- Recognisable prefix (e.g. `tp_`) so secret scanners can detect leaked keys.
- The CLI reads `TASKPLAN_TOKEN`; runners get their key at registration and hand executors a short-lived, narrower token.

### Roles and role bindings

Roles and bindings are resources (`role`, `role-binding`) held in the root plan and valid server-wide (Kubernetes ClusterRole / ClusterRoleBinding analogue; there is no namespaced Role).

| Resource | Fields | Notes |
| --- | --- | --- |
| `role` | `rules`: list of `{types, verbs}` | Verbs: `get`, `list`, `watch`, `create`, `update`, `patch`, `delete`, plus special verbs below |
| `role-binding` | `subjects` (users, groups, service accounts), `roleRef` | Grants the role to every subject, in all plans |

Special verbs for sensitive operations:

| Verb | Guards |
| --- | --- |
| `set-privileged-fields` | Writing `preprompt` and `contextCommands` on tasks |
| `bind` | Setting `task.workspace` (scheduler) |
| `manage-security` | Writing `role`, `role-binding`, `service-account`, `api-key`, `admission-hook` |

Evaluation: default deny, allow rules are additive (no deny rules), checked in the admission chain for writes and on every read, list, watch and MCP call. The audit log records the principal of each write.

**Built-in roles**

| Role | Grants |
| --- | --- |
| `admin` | Everything, including `manage-security` |
| `planner` | Full read/write on plans, tasks, comments; `set-privileged-fields` |
| `agent` | Read and watch tasks; patch tasks; create comments; create and delete leases |
| `runner` | Read and watch tasks; write taskruns, workspaces, leases; patch task status |
| `scheduler` | Read tasks and workspaces; `bind` |
| `viewer` | `get`, `list`, `watch` on everything except security resources |

Consequence: a principal allowed to read tasks reads them in every plan. Strict tenant isolation (separate customers) requires separate taskplan deployments.

Open points:

- [ ] Field-level permissions beyond the privileged fields?
- [ ] Impersonation (`--as`) for admins and for runners acting on behalf of the task creator?
- [ ] API key scoping: restrict a key to a subset of its service account’s roles?

## Milestones

TBD.

## Open questions

- [x] Single-tenant self-hosted, SaaS, or both?

  Decided: single-tenant self-hosted for v1 (local mode + Kubernetes Helm chart). Rejected for v1: SaaS and multi-tenancy, which are non-goals.
- [x] Browser watch transport for the web UI informer: SSE or WebSocket?

  Decided: SSE for the browser; the CLI and operators use NDJSON over chunked HTTP. Rejected: WebSocket.

# PRD review

The core design (generic API server, plans, informers, workspace pools, taskruns) is strong and coherent; the main gaps are that early sections still describe a task-specific tracker, and that several MUST requirements need semantics the “ignorant” core cannot enforce without an admission layer. Findings below are ordered by impact within each group.

## Contradictions to fix

| # | Finding | Recommendation |
| --- | --- | --- |
| C1 | Agent CLI, Architecture endpoint table and MCP tool list use task-specific paths (`/tasks/{id}`, `/tasks/ready`) and no plan argument; Differentiators defines generic `/plans/{plan}/{type}/{id}`. | Rewrite all three on generic paths. CLI: global `--plan` / `TASKPLAN_PLAN`; shortcuts map to generic verbs; MCP exposes generic verbs + a few shortcut tools. |
| C2 | “Only the holder can update or close a claimed task”, “title required”, “reject cycles” are MUST rules, but the core knows nothing about types. | Resolved: admission hooks section added to the PRD. Originally proposed: add an admission layer: per-type JSON Schema validation in core + validating/mutating hooks (in-process plugins or webhooks), Kubernetes admission style. Decide which rules are synchronous (holder check, schema) vs eventual (cycles, dangling refs via operator). Decided: cycles and dangling references on write are synchronous (`dag-cycle-check`); dangling references left by deletes are eventual (DAG validator operator). |
| C3 | `next --claim` is a server endpoint (`POST /tasks/ready/claim`) in Architecture but a client loop (list then create lease, retry on 409) in Differentiators. | Pick one. Client loop keeps the core generic; a server shortcut avoids thundering herds with many agents. Suggest: client loop in v1, shuffled candidates to reduce collisions. |
| C4 | Two claim models coexist without a rule: an AI agent claims via CLI (`claim`, `next --claim`) and the scheduler binds tasks to workspaces for runners. | Add an “Actors and execution modes” section: (a) interactive/self-driven agent pulls and claims; (b) scheduler + runner push mode. Define who holds the lease in each mode (agent identity vs runner identity) and whether a plan or pool allows both. |
| C5 | Ids are unique per type + plan, but plan inheritance makes `2026-12-19:123` in `a` and in `a.b` both visible from `a.b.c`: a short id is ambiguous. | Resolved: one server-wide id generator per day, ids unique across all plans and types. Previously considered: make the day counter global (unique across plans; simplest, recommended) or define a qualified reference syntax `a.b/2026-12-19:123` and nearest-plan resolution. Resolve the open point on counter scope accordingly. |
| C6 | Relations section requires “relates to”, “duplicates” and cross-container links (MUST); the task type only has `parent` and `blockedBy`, and plan rules forbid references to child or sibling plans. | Decide the relation set for v1 (`blockedBy`, `parent`, plus `relatedTo`?) and restate cross-container links as “same plan or ancestor only”. Mark baseline items taskplan deliberately drops. |
| C7 | Workflow section requires configurable statuses per container; task `status` is fixed to five categories (open point). | Decide: categories only in v1 (recommended, matches the generic core) and move custom statuses to a later extension; update the Workflow text. |
| C8 | Core work item baseline lists assignee, reporter, estimate, due date, milestone, custom fields as MUST/SHOULD; the task type replaces assignee by lease and omits reporter. | Add `createdBy` / `updatedBy` to the system envelope (audit, needed for permissions). Annotate the baseline table with how taskplan covers each row (field, label, lease, out of scope). |
| C9 | Activity history is MUST, but the event stream is compacted after a retention window. | Separate the audit log (append-only, kept) from the watch stream (compacted). |
| C10 | Several writers update the same task (agent fields, scheduler `workspace`, runner status): every write bumps `version`, causing frequent optimistic-lock conflicts. | Adopt a spec/status split or field ownership: either a `status` sub-object written via a `/status` subresource, or JSON merge-patch with per-field conflict detection. |
| C11 | Purpose says the baseline is needed “to allow import/export”, but no migration requirement exists. | Add a Migration section (see M8) or drop the claim. |

## Missing PRD sections

| # | Section | What it should contain |
| --- | --- | --- |
| M1 | Problem statement | Concrete pains with Beads (embedded storage + git sync, single-user locking, no server-side scheduling) and with Jira/Linear/GitHub (human-centric, no claim/lease, no workspace execution, rate limits for agents). |
| M2 | Goals and non-goals | Goals: agent-first task DAG, safe concurrent claiming, warm workspaces, extensibility by types. Non-goals (proposed): sprints/agile ceremonies, time tracking, git-based storage, being a CI system, rich text editing. |
| M3 | Personas and use cases | AI coding agent (headless), human planner/reviewer, platform admin (pools, runners), plugin author (operators). 5 to 8 end-to-end use cases, e.g. “planner breaks an epic into a DAG, 4 agents execute in parallel on warm workspaces, human reviews”. |
| M4 | Success metrics | Time from ready to running (scheduling latency), workspace reuse ratio, claim conflict rate, agent throughput (tasks/day), failed-run rate, setup time for a new repo. |
| M5 | Scope and milestones | MVP cut: core API + plans + task + lease + comment + CLI + ready operator. Then runner + workspace + pool + scheduler. Then web UI, MCP, plugins. Each milestone with exit criteria. |
| M6 | Non-functional requirements | Scale targets (tasks per plan, concurrent agents, watchers, events/s), p99 API latency, availability (single node vs HA), durability, backup/restore, retention, API rate limits per agent. |
| M7 | Security and permissions | Resolved: Security and permissions section added, with global roles and bindings and no per-plan override. Originally proposed: users, service accounts (agents, runners, operators), tokens, RBAC per plan and verb (Kubernetes Role/RoleBinding style), inheritance to sub-plans, audit. |
| M8 | Migration and import | Importers for Beads (JSONL), Jira, GitHub, Linear using the concept-mapping table; id mapping and original-key label. |
| M9 | API versioning and compatibility | Resolved: "API versioning and compatibility" subsection added to Architecture (global `/api/v1` prefix, additive-only type schemas, `/api/v2` alongside v1 for breaking changes). Originally proposed: `/apis/{group}/{version}` or `/v1` prefix, type versions, deprecation policy, OpenAPI regenerated when types are registered. |
| M10 | Glossary | plan, task, taskrun, workspace, workspace-pool, runner, scheduler, operator, informer, lease, ready. |

## Missing design topics

| # | Topic | Why it matters / proposal |
| --- | --- | --- |
| D1 | Resolved: type registration (`type` built-in resource, CRD analogue) | See Built-in type: type: fields, example task type, registration, update and deletion rules. |
| D2 | Built-in types not yet specified: `comment`, `lease`, `host` (if kept), `artifact`/output | Each needs fields, id strategy, owner and lifecycle; `lease` is load-bearing for claims and heartbeats. |
| D3 | Garbage collection: owner references, cascading delete, finalizers | Deleting a task (comments, leases, taskruns), a plan (whole subtree, only with `?cascade=true` by an admin, see Built-in type: plan), a busy workspace. Kubernetes `ownerReferences` + finalizers fit the generic core. |
| D4 | Querying generic JSON | Filters on body fields, sort, paging, full-text search over opaque documents: define the query surface (label selectors + field selectors + text) and which fields are indexed (declared in the type). |
| D5 | Watch with plan inheritance and permissions | A watch on `a.b.c` must merge events from `a` and `a.b` and filter by RBAC; define ordering and resume semantics across plans. |
| D6 | Security of `preprompt` and `contextCommands` | Mandatory fields that inject prompt text and shell commands from task data: prompt and command injection vector. Define who may set them, allowlists, sandboxing per executor, secret handling. |
| D7 | `workflow` executor | Listed but undefined: is a workflow a DAG of sub-tasks (taskplan-native) or an external engine? |
| D8 | Human-in-the-loop | Review/approval before `completed` (agents’ output often needs it): a `review` sub-state, an approval resource, or a label convention. |
| D9 | Agent run accounting | Tokens, cost, duration, model per taskrun; budgets per plan; feeds dashboards and success metrics. |
| D10 | Task output contract | How an agent returns results: comment, artifact, branch/PR link, structured `result` field; needed to close the feedback loop and for dependants’ `contextCommands`. |
| D11 | Time-based features | Deferred start, deadlines, recurring tasks: in or out of scope; affects the scheduler name decision. |
| D12 | Retries and timeouts | Max attempts, backoff, run timeout, stuck-run detection: owned by task, pool or scheduler. |
| D13 | Notifications | Webhooks are mentioned; define subscriptions (user, plan, label) and delivery guarantees, or state they are just operators. |
| D14 | Single-user / local mode | Beads users value zero setup: an embedded single-process mode (`taskplan server --local`) eases adoption without breaking the client-server model. |

## Risks

- Kubernetes-style generality adds conceptual load: users must learn plans, types, leases, operators. Mitigate with batteries-included defaults (built-in types and operators on by default, task-centric CLI shortcuts).
- Eventual consistency of the `ready` label: `next` can return a task whose blocker reopened a moment ago. Mitigated: the lease create re-checks readiness at admission (see Claim semantics); the race between admission and write is accepted and documented.
- Day-based ids reset at midnight: agents that persist short ids break; enforce canonical ids everywhere (already stated) and reject short forms in the API.
- Scope breadth: tracker + scheduler + runner + workspace manager + web UI + MCP is several products. The milestone cut (M5) is the main risk control.

## What works well

- Clear separation: generic core, semantics in types and operators; extensibility without server changes.
- Claims as lease resources using id uniqueness: simple, atomic, no special lock API.
- Plan hierarchy with upward-only visibility: a real improvement over flat namespaces for team/project/feature isolation.
- Workspace pools with warm reuse and an explicit cleaning phase: addresses the real cost of monorepo checkouts.
- Reader-writer access on workspaces via optimistic concurrency on `usage`: no extra core feature.
- Agent ergonomics: JSON-only CLI output, stable exit codes, MCP generated from OpenAPI so interfaces never drift.
- Informer contract and level-based reconcile: robust to duplicate and missed events.

## Suggested next edits

1. Fix C1 to C5 (they change the API surface).
2. Write M1 to M5 (they frame scope and priorities).
3. Specify D1 to D3 (type registration, remaining built-in types, garbage collection) before any implementation.
