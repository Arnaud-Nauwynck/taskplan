# Project Instructions for AI Agents

This file provides instructions and context for AI coding agents working on this project.

<!-- BEGIN BEADS INTEGRATION v:1 profile:minimal hash:cdcea925 -->
## Beads Issue Tracker

This project uses **bd (beads)** for issue tracking. Run `bd prime` to see full workflow context and commands.

### Quick Reference

```bash
bd ready              # Find available work
bd show <id>          # View issue details
bd update <id> --claim  # Claim work
bd close <id>         # Complete work
```

### Rules

- Use `bd` for ALL task tracking — do NOT use TodoWrite, TaskCreate, or markdown TODO lists
- Run `bd prime` for detailed command reference and session close protocol
- Use `bd remember` for durable project facts — not per-tool memory files, which fragment across accounts; keep per-operator preferences in your harness's own memory

**Architecture in one line:** issues live in a local Dolt DB; sync uses `refs/dolt/data` on your git remote; `.beads/issues.jsonl` is a passive export. See https://github.com/gastownhall/beads/blob/main/docs/core-concepts/sync-concepts.md for details and anti-patterns.

## Agent Context Profiles

The managed Beads block is task-tracking guidance, not permission to override repository, user, or orchestrator instructions.

- **Conservative (default)**: Use `bd` for task tracking. Do not run git commits, git pushes, or Dolt remote sync unless explicitly asked. At handoff, report changed files, validation, and suggested next commands.
- **Minimal**: Keep tool instruction files as pointers to `bd prime`; use the same conservative git policy unless active instructions say otherwise.
- **Team-maintainer**: Only when the repository explicitly opts in, agents may close beads, run quality gates, commit, and push as part of session close. A current "do not commit" or "do not push" instruction still wins.

## Session Completion

This protocol applies when ending a Beads implementation workflow. It is subordinate to explicit user, repository, and orchestrator instructions.

1. **File issues for remaining work** - Create beads for anything that needs follow-up
2. **Run quality gates** (if code changed) - Tests, linters, builds
3. **Update issue status** - Close finished work, update in-progress items
4. **Handle git/sync by active profile**:
   ```bash
   # Conservative/minimal/default: report status and proposed commands; wait for approval.
   git status

   # Team-maintainer opt-in only, unless current instructions forbid it:
   git pull --rebase
   git push
   git status
   ```
5. **Hand off** - Summarize changes, validation, issue status, and any blocked sync/commit/push step

**Critical rules:**
- Explicit user or orchestrator instructions override this Beads block.
- Do not commit or push without clear authority from the active profile or the current user request.
- If a required sync or push is blocked, stop and report the exact command and error.
<!-- END BEADS INTEGRATION -->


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
