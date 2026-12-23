#!/usr/bin/env bash
# ralph.sh: Ralph loop over beads. Each iteration claims one ready bead and
# runs a fresh `claude -p` on it. If the bead is not closed afterwards (claude
# failed, or the agent stopped without closing it), the attempt counts as failed
# and claude is relaunched on the same bead with the next model in MODELS.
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
#   CLAUDE_ARGS extra args for claude (default: DEFAULT_CLAUDE_ARGS below);
#               set it to "" to run claude with no extra args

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
# and run `bd` (show/close/unclaim) without prompting.
DEFAULT_CLAUDE_ARGS="--permission-mode acceptEdits --allowedTools Bash(bd:*) Bash(git status:*) Bash(mvn:*) Bash(./mvnw:*) Bash(export JAVA_HOME=*) Bash(JAVA_HOME=*) Bash(npm:*)"
CLAUDE_ARGS="${CLAUDE_ARGS-$DEFAULT_CLAUDE_ARGS}"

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
  local prompt="Work on bead $id. You ($ASSIGNEE) have already claimed it: the assignee shown by bd show is you, so this is not another worker's claim. Run 'bd show $id' for the details. Implement it and run the relevant tests. Do not commit or push. When it is done: run 'git status --short' to list the files you modified; run: bd comments add $id '<summary of the work, then the list of modified files>'; then run: bd close $id --reason '<one-line summary>'. If you cannot finish it, run: bd comments add $id '<why it could not be finished>', then run: bd unclaim $id and stop.$retry_note"
  local log="$LOG_DIR/$id.$model.log" rc=0

  # shellcheck disable=SC2086
  claude -p "$prompt" --model "$model" $CLAUDE_ARGS --output-format text > "$log" 2>&1 &
  CLAUDE_PID=$!
  wait "$CLAUDE_PID" || rc=$?
  CLAUDE_PID=""
  return "$rc"
}

for ((i = 1; i <= MAX_ITER; i++)); do
  if [[ -e "$STOP_FILE" ]]; then
    echo "ralph: stop file $STOP_FILE found, stopping."
    rm -f "$STOP_FILE"
    exit 0
  fi

  # `bd ready --json` prints an array of ready issues; take the first one.
  ready=$(bd ready --json) || { echo "ralph: bd ready failed" >&2; exit 1; }
  id=$(jq -r '.data[0].id // empty' <<<"$ready")
  if [[ -z "$id" ]]; then
    echo "ralph: no ready beads left after $((i - 1)) iterations."
    exit 0
  fi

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
    if ! run_claude "$id" "$model" "$attempt"; then
      echo "ralph: claude exited non-zero on $id with $model (log: $LOG_DIR/$id.$model.log)" >&2
    fi

    if [[ "$(bead_field "$id" status)" == "closed" ]]; then
      closed=1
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
