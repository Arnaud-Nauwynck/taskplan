# Agent Instructions

## Issue tracking: beads

This project uses **bd (beads)**. Run `bd prime` for the full command reference and workflow.

```bash
bd ready                # Find available work
bd show <id>            # View issue details
bd update <id> --claim  # Claim work
bd close <id>           # Complete work
```

- Use `bd` for ALL task tracking: no TodoWrite, TaskCreate or markdown TODO lists.
- Keep durable project facts in `bd remember`, not in per-tool memory files.
- Do not `git commit`, `git push` or `bd dolt push` unless explicitly asked.
- At the end of a session: file beads for remaining work, run quality gates if code changed, update issue status, then report changes, validation and suggested commands.
- Issues live in a local Dolt DB, synced through `refs/dolt/data` on the git remote; `.beads/issues.jsonl` is only a passive export ([sync concepts](https://github.com/gastownhall/beads/blob/main/docs/core-concepts/sync-concepts.md)).

## Build & Test

See the "Build & Test", "Architecture Overview" and "Conventions & Patterns" sections of CLAUDE.md (JDK 25 via `JAVA_HOME`, `make build`, `make test`, `make lint`, `make format`).

## Non-Interactive Shell Commands

**ALWAYS use non-interactive flags** with file operations to avoid hanging on confirmation prompts.

Shell commands like `cp`, `mv`, and `rm` may be aliased to include `-i` (interactive) mode on some systems, causing the agent to hang indefinitely waiting for y/n input.

**Use these forms instead:**
```bash
# Force overwrite without prompting
cp -f source dest           # NOT: cp source dest
mv -f source dest           # NOT: mv source dest
rm -f file                  # NOT: rm file

# For recursive operations
rm -rf directory            # NOT: rm -r directory
cp -rf source dest          # NOT: cp -r source dest
```

**Other commands that may prompt:**
- `scp` - use `-o BatchMode=yes` for non-interactive
- `ssh` - use `-o BatchMode=yes` to fail instead of prompting
- `apt-get` - use `-y` flag
- `brew` - use `HOMEBREW_NO_AUTO_UPDATE=1` env var
