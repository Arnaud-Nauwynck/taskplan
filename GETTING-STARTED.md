# Getting started with taskplan

taskplan is a task tracker for AI agents and the people who work with them. You keep tasks in *plans*, declare what blocks what, and let an agent (or you) ask "what can I work on now?" and claim a task so nobody else takes it.

This guide is for end users: you install the `taskplan` command, run a server on your own machine, and start creating and working through tasks. For the design see [PRD.md](PRD.md); for the implementation see [PRD-technical.md](PRD-technical.md).

Contents:

1. [What you need](#1-what-you-need)
2. [Get the `taskplan` command](#2-get-the-taskplan-command)
3. [Start a local server](#3-start-a-local-server)
4. [Open the web UI](#4-open-the-web-ui)
5. [Core concepts](#5-core-concepts)
6. [Your first tasks](#6-your-first-tasks)
7. [Dependencies and ready work](#7-dependencies-and-ready-work)
8. [Working on a task: claim, comment, close](#8-working-on-a-task-claim-comment-close)
9. [Configuration](#9-configuration)
10. [Using taskplan from an AI agent](#10-using-taskplan-from-an-ai-agent)
11. [Output format and exit codes](#11-output-format-and-exit-codes)
12. [Troubleshooting](#12-troubleshooting)

---

## 1. What you need

- **Java 25** (JDK or GraalVM) on the machine that runs the server. It is needed to start the server; the `taskplan` command itself is a native executable when it was built that way.
- **GNU make** and the project sources, if you build from a checkout.
- A Linux, macOS or Windows machine. The local server listens on `127.0.0.1` only.

If you have a release archive instead of a checkout, you only need the archive contents (see step 2) plus Java 25 for the server.

## 2. Get the `taskplan` command

### Option A: from a checkout

```sh
make build                    # server jar, CLI and web UI, no tests
cli/bin/taskplan version      # prints the version and the git commit as JSON
```

`make build` needs `JAVA_HOME` to point to a JDK 25. You can set it once in an untracked `local.mk` in the project root:

```make
JAVA_HOME = /path/to/jdk-25
```

To get a native `taskplan` executable instead of a jar launcher, build with GraalVM for JDK 25 as `JAVA_HOME` (`make cli`).

### Option B: from a release archive

Each release contains, for your platform, `taskplan_<version>_<os>_<arch>.tar.gz` (or `.zip` on Windows) with the native `taskplan` executable, and `taskplan_<version>_portable.jar`, which runs on any JDK 25:

```sh
java -jar taskplan_<version>_portable.jar version
```

Verify the download against `taskplan_<version>_checksums.txt` (`sha256sum -c`). Put the `taskplan` executable somewhere on your `PATH`, for example `~/.local/bin`.

Run `taskplan --help` for the list of commands. For the options of one command, run it without its required arguments (for example `taskplan create` or `taskplan claim`): the usage message lists every option. Some commands do not accept `--help` directly.

## 3. Start a local server

One command starts a server for you, on this machine, for you alone:

```sh
taskplan server --local
```

What it does:

- starts the server in the background on `http://127.0.0.1:8080`;
- keeps its data in `$XDG_DATA_HOME/taskplan` (default `~/.local/share/taskplan`);
- writes the server URL and an admin token into your client configuration file (`$XDG_CONFIG_HOME/taskplan/config.yaml`, default `~/.config/taskplan/config.yaml`, readable by you only). Other lines in that file are kept, but an existing URL and token there are replaced;
- prints `{"url", "token", "dataDir"}` on stdout, and the process id and the log location on stderr. The server log is `server.log` in the data directory.

Useful options:

```sh
taskplan server --local --port 8090            # another port
taskplan server --local --data /some/dir       # another data directory
```

If the port already has a server answering, `--local` refuses to start a second one. Check that the server is up:

```sh
curl http://127.0.0.1:8080/actuator/health
```

Notes:

- The server jar is found through `TASKPLAN_SERVER_JAR`, otherwise `taskplan-server.jar` next to the `taskplan` command, otherwise `server/target/taskplan-server.jar` in a checkout. Run `make server` if it is missing.
- The server needs a Java 25 runtime: `JAVA_HOME`, or `java` on your `PATH`.
- The Docker variant (`--docker`) is not available yet.

To stop the server, end its process (the process id is printed when you start it), for example `kill <pid>`.

## 4. Open the web UI

The server serves the web UI at the same address: open <http://127.0.0.1:8080> in a browser. It starts on the root plan's task list. The pages are:

| Page | What it shows |
| --- | --- |
| Tasks (`/plans/<plan>/tasks`) | Task grid for a plan |
| Board (`/plans/<plan>/board`) | Tasks grouped by status |
| DAG (`/plans/<plan>/dag`) | Tasks and their dependencies as a graph |
| Task (`/plans/<plan>/task/<id>`) | One task: spec, comments, context, dependencies, lease |
| Dashboards, Agents, Workspaces | Overview of activity, agents, and runner workspaces |
| Resources (`/resources/<type>`) | Raw resources of any type |

The UI and the CLI work on the same data, so anything you create in one shows up in the other.

## 5. Core concepts

**Plan.** A named container for tasks, written as a dotted path such as `demo` or `myproject.feature-x`. Plans nest: `myproject.feature-x` is a sub-plan of `myproject`. A task belongs to exactly one plan. Most commands need a plan; you give it with `--plan` or the `TASKPLAN_PLAN` variable (section 9).

**Task.** The unit of work. Each task has:

| Field | Meaning | Set with |
| --- | --- | --- |
| `id` | Short, server-generated, day-based id. Unique within the plan. Short forms are accepted. | (automatic) |
| `title` | One line. Required. | `--title` |
| `spec` | Description in Markdown. | `--spec` (`-` reads stdin) |
| `status` | `backlog`, `unstarted`, `started`, `completed` or `canceled` | `--status` on create; `claim`, `close` |
| `kind` | `bug`, `feature`, `task` or `epic` (default `task`) | `--kind` |
| `priority` | `0` (highest) to `4` | `--priority` |
| `size` | `XS`, `S`, `M`, `L`, `XL` or a number of points | `--size` |
| `estimate` | Duration as ISO 8601, e.g. `PT2H` | `--estimate` |
| `parent` | Parent task, for hierarchy (epic → task) | `--parent` |
| `blockedBy` | Tasks that must be completed first | `--blocked-by` |
| `labels` | Free `key=value` tags | `--label` |

Tasks also get `createdBy`, `createdTime` and `updatedTime` automatically.

**Status.** Five fixed categories: *backlog* (not planned yet), *unstarted* (ready to be picked up), *started* (in progress), *completed* and *canceled*. A task that is blocked by unfinished tasks is shown as blocked, but its status does not change.

**Close reason.** When a task is closed, the reason is `done` (default), `wontdo`, or `duplicate` (with `--duplicate-of <id>`). `--canceled` sets status `canceled` regardless.

**Lease (claim).** A claim reserves a task for one agent or person for a limited time (the *lease*), and moves it to `started`. Only the holder can renew or release it. A lease that expires makes the task available again.

**Comment and context.** Comments are notes on a task. *Context* is the output of earlier tasks, which an agent reads before it starts (section 10).

## 6. Your first tasks

Use a plan of your own so you do not mix with other work. Everything below assumes `taskplan server --local` is running and the plan is `demo`.

```sh
# Create a task (the type defaults to "task")
taskplan --plan demo create --title "Write the README" --priority 1 --kind task

# Create a task with a description and a size
taskplan --plan demo create --title "Set up CI" --size M \
  --spec "Run make test on every push."

# Describe it in Markdown from a file
taskplan --plan demo create --title "Release notes" --spec - < notes.md

# Create a whole task from JSON
echo '{"title":"From JSON","kind":"feature","priority":2}' | taskplan --plan demo create -f -
```

The command prints the created task as JSON. Note its `id`; it is the handle for all later commands.

```sh
taskplan --plan demo list task                  # all tasks of the plan
taskplan --plan demo list task --field-selector status=unstarted   # only unstarted tasks
taskplan --plan demo list task -l due=2026-12-31                    # by label (set with --label)
taskplan --plan demo show <id>                  # one task
taskplan --plan demo show <id> --with comments,deps,lease   # with extra parts
```

Change a task:

```sh
taskplan --plan demo update <id> --set priority=0
taskplan --plan demo update <id> --set title="Write the README (draft)"
taskplan --plan demo update <id> --comment "Waiting for the logo."
taskplan --plan demo update <id> --label due=2026-12-31
```

`--set field=value` changes any field; use dots for nested fields. Use `--if-match <version>` to change a task only if nobody else changed it since you read it.

Delete a task you no longer want (this is permanent):

```sh
taskplan --plan demo delete task <id>
```

Every command prints JSON on stdout (add `--pretty` for indented JSON).

## 7. Dependencies and ready work

A task is **ready** when its status is `unstarted` and every task in its `blockedBy` list is completed. Ready tasks are what you should work on next.

```sh
taskplan --plan demo create --title "Design the API" --priority 1          # id A
taskplan --plan demo create --title "Implement the API" --blocked-by A     # id B

taskplan --plan demo next                 # lists ready tasks: A (B is blocked)
taskplan --plan demo update B --blocked-by A   # add a dependency later
taskplan --plan demo update B --remove-blocked-by A
```

`next` lists ready tasks ordered by priority, then by age. Filter them with `--type bug` or `-l label=value`.

To structure work, use a parent:

```sh
taskplan --plan demo create --kind epic --title "Launch v1"          # id E
taskplan --plan demo create --title "Write docs" --parent E
```

Other links you can use: `--discovered-from <id>` records that a task was found while working on another.

## 8. Working on a task: claim, comment, close

```sh
taskplan --plan demo next --claim         # take the first ready task that can be claimed
taskplan --plan demo claim <id> --ttl 2h  # or claim a specific task, lease for 2 hours
taskplan --plan demo claim <id> --renew   # extend your lease while you still work on it
```

If you stop working on a task without finishing it, release it, optionally with a note for the next person:

```sh
taskplan --plan demo unclaim <id> --comment "Blocked on the DB schema; picking up tomorrow."
```

Finish it:

```sh
taskplan --plan demo close <id> --summary "Docs written and reviewed."
taskplan --plan demo close <id> --reason wontdo --comment "Out of scope for v1."
taskplan --plan demo close <id> --reason duplicate --duplicate-of <other-id>
taskplan --plan demo close <id> --files src/README.md --files docs/x.md   # record output files
taskplan --plan demo close <id> --files-from-git                          # or take them from git
```

`close` reports which tasks this close unblocked, so you know what became ready.

## 9. Configuration

The `taskplan` command reads its settings in this order: command-line option, then environment variable, then the configuration file.

| Setting | Option | Environment variable | Config key |
| --- | --- | --- | --- |
| Server URL | `--server` | `TASKPLAN_URL` | `url` (default `http://localhost:8080`) |
| Token | `--token` | `TASKPLAN_TOKEN` | `token` |
| Default plan | `--plan` | `TASKPLAN_PLAN` | `plan` |
| Agent name (recorded on writes) | `--agent` | `TASKPLAN_AGENT` | `agent` |

Check the effective settings, with the token masked:

```sh
taskplan config view
```

Set a default plan so you can leave out `--plan`: put `plan: demo` in the configuration file, or `export TASKPLAN_PLAN=demo` in your shell.

Keep the token private: anyone with it can act as its owner.

## 10. Using taskplan from an AI agent

Agents use the same commands. A typical agent loop:

```sh
taskplan --plan demo next --claim --type task       # claim a ready task
taskplan context                                    # outputs of the tasks before it
# ... do the work ...
taskplan close "$TASKPLAN_TASK" --summary - < summary.md --files-from-git
```

- `context` returns the summaries of the completed tasks this one depends on, so the agent does not start blind. Limit its size with `--max-chars` and its depth with `--depth`.
- Leave a record for the next agent with `taskplan update <id> --context <file>` or a `--comment`.
- Set the agent name with `--agent` (or `TASKPLAN_AGENT`); writes record it.
- `taskplan mcp` runs an MCP server on stdin/stdout that forwards to the server, for MCP clients that cannot call HTTP.

**Runners.** A *runner* is a process on a machine that runs tasks in workspaces for a workspace pool (`taskplan runner --pool <id> --slots 2`). Runner workspaces live under `--root` (default `/var/lib/taskplan`; use a directory you own, such as `--root ~/taskplan-work`). Logs of a run are shown with `taskplan logs <taskrun-id> -f`. Runners are an advanced feature; start with agents and the UI.

## 11. Output format and exit codes

- **stdout** carries only JSON: the result of the command, or on failure an error object (`type`, `title`, `status`, `code`, `detail`). You can pipe it to `jq`.
- **stderr** carries usage messages and diagnostics.
- The exit code tells what happened:

| Code | Meaning |
| --- | --- |
| `0` | OK |
| `2` | Nothing ready (`next` found no task) |
| `3` | Conflict (for example `--if-match` version changed, or the task is claimed by someone else) |
| `4` | Not found |
| `5` | Invalid input |
| `6` | Authentication or authorization failed |
| `7` | Server unavailable (not running, or unreachable) |

Other useful commands:

```sh
taskplan export > backup.jsonl        # all resources as JSON Lines
taskplan import < backup.jsonl        # into --plan; ids are renumbered, re-running is safe
taskplan version
```

## 12. Troubleshooting

| Symptom | What to check |
| --- | --- |
| Plan missing error | Pass `--plan <name>` or set `TASKPLAN_PLAN` / `plan` in the config (section 9). |
| `"code":"unavailable"` (exit 7) | The server is not running or not reachable. Start it with `taskplan server --local`, check `server.log` in the data directory, or check that the port is not used by another program. |
| `taskplan server --local` refuses to start | A server already answers on that port. Use `--port` for another one, or stop the existing server. |
| `Unknown option: '--help'` | Run the command without its required arguments to see its usage, as described in section 2. |
| Exit 6 (auth) | The token is missing, wrong or does not allow the action. Check `taskplan config view`. |
| `claim` fails | Someone else holds the lease, or the task is not claimable (blocked or closed). Check `taskplan show <id> --with lease,deps`. |
| `next` shows nothing | No task is ready: all are blocked, started or completed. Check the DAG page in the UI. |
| Server does not start: Java | Set `JAVA_HOME` to a Java 25 runtime, or put `java` 25 on your `PATH`. |
| Server jar not found | Run `make server` in the checkout, or set `TASKPLAN_SERVER_JAR`. |

When asking for help, include the output of `taskplan version` and the last lines of `server.log`.

---

Next steps: try `taskplan --plan demo next --claim` on a few tasks, open the Board and DAG pages in the UI, and read [PRD.md](PRD.md) for the full model.
