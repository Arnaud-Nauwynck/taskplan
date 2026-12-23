#!/usr/bin/env bash
# ralph.sh: Ralph loop over beads. Each iteration claims one ready bead and
# runs a fresh `claude -p` on it. If the bead is not closed afterwards (claude
# crashed, or the agent left the bead in progress), the attempt counts as failed
# and claude is relaunched on the same bead with the next model in MODELS.
# If the agent exited cleanly and released the bead (it was blocked), the loop
# does not escalate. Epic beads (label "epic") and beads that already have an
# assignee are never claimed, and each bead is tried at most once per run.
# When the bead is closed, or every model has been tried, the loop moves on.
# If the script itself gets SIGINT, SIGTERM or SIGHUP, it stops the running
# claude and unclaims the current bead with reason "process stopped".
#
# Usage (from the repo root):
#   bash ralph.sh
#   ASSIGNEE=worker-1 MAX_ITER=10 bash ralph.sh
#   MODELS="sonnet opus" bash ralph.sh
#
# Env vars:
#   ASSIGNEE   name recorded on claimed beads   (default: ralph-<pid>)
#   MAX_ITER   maximum number of iterations      (default: 50)
#   LOG_DIR    where per-bead claude logs go     (default: .ralph-logs)
#   STOP_FILE  create this file to stop cleanly (default: .ralph-stop)
#   MODELS     models tried in order per bead, space-separated
#              (default: "haiku sonnet opus")
#   CLAUDE_ARGS replaces the default claude args (DEFAULT_CLAUDE_ARGS below),
#               split on whitespace; set it to "" to run claude with no extra args

# set -x

set -uo pipefail

ASSIGNEE="${ASSIGNEE:-ralph-$$}"
MAX_ITER="${MAX_ITER:-50}"
LOG_DIR="${LOG_DIR:-.ralph-logs}"
STOP_FILE="${STOP_FILE:-.ralph-stop}"
MODELS="${MODELS:-haiku sonnet opus}"
read -r -a MODEL_LIST <<<"$MODELS"
if (( ${#MODEL_LIST[@]} == 0 )); then
  echo "ralph: MODELS is empty" >&2
  exit 1
fi
# Every bd call made by this script (and by the claude agents it starts)
# records ASSIGNEE as the actor, so claims are attributed to this worker.
export BEADS_ACTOR="$ASSIGNEE"
# Default permissions for the headless agents: edit files without prompting,
# run `bd` (show/close/unclaim) and the build tools, and look things up on the web
# (some beads need current facts, e.g. licence terms), drive a browser with
# Playwright (`npx playwright ...`, `npx @playwright/test ...`) for UI beads, and
# start a local PostgreSQL for the Pg* tests (initdb and pg_ctl from the PostgreSQL 16
# install). An array, so every rule
# stays one argument even when it contains a space such as "Bash(git push:*)".
# git is allowed (some beads build fixture repositories), but the plain forms that
# would commit, push or discard uncommitted work in this repo are denied. Rules
# match the command prefix, so `git -C <dir> commit` still works for fixture
# repositories; it is a guard against mistakes, not a sandbox.
DEFAULT_CLAUDE_ARGS=(
  --permission-mode acceptEdits
  --allowedTools 'Bash(bd:*)' 'Bash(git:*)' 'Bash(mvn:*)' 'Bash(./mvnw:*)'
                 'Bash(export JAVA_HOME=*)' 'Bash(JAVA_HOME=*)' 'Bash(java:*)' 'Bash(npm:*)'
                 'Bash(npx playwright:*)' 'Bash(npx @playwright/test:*)'
                 'Bash(/usr/lib/postgresql/16/bin/initdb:*)' 'Bash(/usr/lib/postgresql/16/bin/pg_ctl:*)'
                 WebSearch WebFetch
  --disallowedTools 'Bash(git commit:*)' 'Bash(git push:*)' 'Bash(git reset:*)'
                    'Bash(git clean:*)' 'Bash(git checkout:*)' 'Bash(git switch:*)'
                    'Bash(git restore:*)' 'Bash(git stash:*)'
)
# A CLAUDE_ARGS env var replaces the defaults. It is split on whitespace, so it
# only suits flags whose values contain no spaces; CLAUDE_ARGS="" means no extra args.
if [[ -n "${CLAUDE_ARGS+x}" ]]; then
  read -r -a CLAUDE_ARGS_LIST <<<"$CLAUDE_ARGS"
else
  CLAUDE_ARGS_LIST=("${DEFAULT_CLAUDE_ARGS[@]}")
fi

# Opt in to the v2 JSON envelope early (silences bd's v2.0 NOTE). With it,
# --json output is {"data": [...], "schema_version": ...}, so read .data[0].
export BD_JSON_ENVELOPE=1

for cmd in bd claude jq; do
  command -v "$cmd" >/dev/null 2>&1 || { echo "ralph: missing command: $cmd" >&2; exit 1; }
done

mkdir -p "$LOG_DIR"

# Claim a bead for $ASSIGNEE. --claim is atomic: it sets the assignee to us and
# status to in_progress. Verify the assignee afterwards: a claim can report
# success without changing the owner when another worker holds a live claim.
claim_bead() {
  local id=$1
  bd update "$id" --claim >/dev/null || return 1
  [[ "$(bead_field "$id" assignee)" == "$ASSIGNEE" ]]
}

# Print one field (status, assignee, ...) of a bead. `bd show --json` returns
# the issues in .data, so the field is at .data[0].<field>.
bead_field() {
  bd show "$1" --json 2>/dev/null | jq -r --arg f "$2" '.data[0][$f] // empty'
}

# Bead and claude process currently in flight, read by the signal handler.
CURRENT_ID=""
CLAUDE_PID=""

# On SIGINT/SIGTERM/SIGHUP: stop the running claude agent, release the bead we
# hold with reason "process stopped", then exit. --if-assignee makes the release
# a compare-and-swap, so a claim now held by another worker is never clobbered.
on_signal() {
  local sig=$1
  trap - INT TERM HUP   # ignore repeated signals while cleaning up
  echo "ralph: caught SIG$sig, stopping." >&2
  if [[ -n "$CLAUDE_PID" ]]; then
    # Children first (tool subprocesses such as mvn or npm), then claude itself.
    pkill -TERM -P "$CLAUDE_PID" 2>/dev/null
    kill "$CLAUDE_PID" 2>/dev/null
    wait "$CLAUDE_PID" 2>/dev/null
  fi
  if [[ -n "$CURRENT_ID" ]]; then
    echo "ralph: unclaiming $CURRENT_ID (process stopped)." >&2
    if ! bd unclaim "$CURRENT_ID" --reason "process stopped" --if-assignee "$ASSIGNEE" >&2; then
      echo "ralph: could not unclaim $CURRENT_ID; release it by hand with: bd unclaim $CURRENT_ID" >&2
    fi
  fi
  case "$sig" in INT) exit 130 ;; TERM) exit 143 ;; HUP) exit 129 ;; esac
}
trap 'on_signal INT' INT
trap 'on_signal TERM' TERM
trap 'on_signal HUP' HUP

# Run one claude attempt on $id with $model. Attempt 1 gets the normal prompt;
# later attempts are told that an earlier attempt failed. claude runs in the
# background and is waited on, so a signal reaches the trap while it runs.
run_claude() {
  local id=$1 model=$2 attempt=$3 retry_note=""
  if (( attempt > 1 )); then
    retry_note=" A previous attempt at this bead failed and you are the stronger model taking over: run 'bd show $id --include-comments' first to see what was tried, and do not repeat a failed approach blindly."
  fi
  local prompt="Work on bead $id. You ($ASSIGNEE) have already claimed it: the assignee shown by bd show is you, so this is not another worker's claim. Run 'bd show $id' for the details. Implement it and run the relevant tests. Do not commit, push or discard changes in this repository. If the bead needs throwaway fixture repositories, always run git on them as 'git -C <dir> ...' (plain git commit, push, reset, clean, checkout, switch, restore and stash are denied). When it is done: run 'git status --short' to list the files you modified; run: bd comments add $id '<summary of the work, then the list of modified files>'; then run: bd close $id --reason '<one-line summary>'. If you cannot finish it, run: bd comments add $id '<why it could not be finished>', then run: bd unclaim $id and stop.$retry_note"
  local log="$LOG_DIR/$id.$model.log" rc=0

  claude -p "$prompt" --model "$model" "${CLAUDE_ARGS_LIST[@]}" --output-format text > "$log" 2>&1 &
  CLAUDE_PID=$!
  wait "$CLAUDE_PID" || rc=$?
  CLAUDE_PID=""
  return "$rc"
}

# Beads already tried in this run (claim refused, released as blocked, or every
# model failed), as a JSON array. They can still be listed by `bd ready`, so they
# are excluded explicitly: otherwise the first one would be picked forever.
TRIED='[]'

for ((i = 1; i <= MAX_ITER; i++)); do
  if [[ -e "$STOP_FILE" ]]; then
    echo "ralph: stop file $STOP_FILE found, stopping."
    rm -f "$STOP_FILE"
    exit 0
  fi

  # `bd ready --json` returns {"data": [...]}; take the first ready issue that
  # is not an epic. Epics are umbrella beads (label "epic") that one agent
  # cannot close in one session, so they are never claimed. --unassigned leaves
  # out open beads that still have an assignee: --claim would refuse them.
  ready=$(bd ready --unassigned --limit 0 --json) || { echo "ralph: bd ready failed" >&2; exit 1; }
  id=$(jq -r --argjson tried "$TRIED" '
    [.data[]
     | select((.labels // []) | index("epic") | not)
     | select(.id as $id | $tried | index($id) | not)][0].id // empty' <<<"$ready")
  if [[ -z "$id" ]]; then
    echo "ralph: no untried ready beads left after $((i - 1)) iterations."
    exit 0
  fi

  TRIED=$(jq -c --arg id "$id" '. + [$id]' <<<"$TRIED")

  if ! claim_bead "$id"; then
    echo "ralph: could not claim $id for $ASSIGNEE (held by another worker?), skipping." >&2
    continue
  fi

  echo "== iteration $i/$MAX_ITER: $id"
  CURRENT_ID="$id"
  closed=0
  for ((a = 0; a < ${#MODEL_LIST[@]}; a++)); do
    model=${MODEL_LIST[a]}
    attempt=$((a + 1))
    if (( a > 0 )); then
      # A failed attempt may have released the claim: take it back before retrying.
      if [[ "$(bead_field "$id" assignee)" != "$ASSIGNEE" ]] && ! claim_bead "$id"; then
        echo "ralph: could not re-claim $id for retry, giving up on it." >&2
        break
      fi
    fi
    echo "   attempt $attempt/${#MODEL_LIST[@]}: model=$model"
    rc=0
    run_claude "$id" "$model" "$attempt" || rc=$?
    if (( rc != 0 )); then
      echo "ralph: claude exited non-zero on $id with $model (log: $LOG_DIR/$id.$model.log)" >&2
    fi

    if [[ "$(bead_field "$id" status)" == "closed" ]]; then
      closed=1
      break
    fi
    # A clean exit that released the bead (status back to open) means the agent
    # deliberately stopped because it is blocked, not that it failed. A stronger
    # model would hit the same blocker, so do not escalate.
    if (( rc == 0 )) && [[ "$(bead_field "$id" status)" == "open" ]]; then
      echo "ralph: $id released as blocked by $model (see its comments); not escalating."
      break
    fi
    echo "ralph: $id not closed after attempt with $model."
  done

  # Safety net: if no attempt closed the bead, release it so it does not stay
  # stuck in in_progress. Only unclaim when we still hold it, never another
  # worker's claim.
  if (( ! closed )); then
    status=$(bead_field "$id" status)
    assignee=$(bead_field "$id" assignee)
    if [[ "$status" == "in_progress" && "$assignee" == "$ASSIGNEE" ]]; then
      echo "ralph: $id still in_progress, unclaiming."
      if ! bd unclaim "$id"; then
        echo "ralph: could not unclaim $id; release it by hand with: bd unclaim $id" >&2
      fi
    fi
  fi
  CURRENT_ID=""

  # Report the outcome of this bead: its final status and latest comment.
  result=$(bd show "$id" --json --include-comments 2>/dev/null)
  final_status=$(jq -r '.data[0].status // "unknown"' <<<"$result")
  final_assignee=$(jq -r '.data[0].assignee // "none"' <<<"$result")
  last_comment=$(jq -r '(.data[0].comments // []) | last | (.text // .body // .content // empty)' <<<"$result")
  echo "== result $id: status=$final_status assignee=$final_assignee"
  if [[ -n "$last_comment" ]]; then
    echo "   last comment: $last_comment"
  else
    echo "   last comment: (none)"
  fi
done

echo "ralph: reached MAX_ITER=$MAX_ITER."
