#!/usr/bin/env bash
# Recommended slot recipe (PRD-technical.md, "Workspace runner"): what the runner should do in Java.
#
#   slot.sh mirror    <url> <repo.git>                                  create the shared partial repository
#   slot.sh fetch     <repo.git>                                        update it (serialized with flock)
#   slot.sh provision <repo.git> <slot> <baseRef> [sparsePath...]       create a slot
#   slot.sh clean     <repo.git> <slot> <baseRef> [cachePath...]        fetch and reset a slot for reuse
#   slot.sh remove    <repo.git> <slot>
#
# baseRef is a branch of the remote (main means origin/main).
set -euo pipefail

# Writers of the shared repository (its config and refs) run one at a time.
locked() { local repo=$1; shift; flock "$repo/taskplan.lock" "$@"; }

mirror() {
  local url=$1 repo=$2
  # Not --mirror: that maps refs/*:refs/*, so a fetch --prune deletes the branches created in slots and a
  # plain `git push` in a slot becomes push --mirror. Remote branches go to refs/remotes/origin instead.
  git init -q --bare "$repo"
  git -C "$repo" remote add origin "$url"
  git -C "$repo" config remote.origin.promisor true
  git -C "$repo" config remote.origin.partialclonefilter blob:none
  git -C "$repo" config gc.auto 0             # maintenance is run by the runner, not by a random fetch
  git -C "$repo" config maintenance.auto false
  git -C "$repo" config repack.writeBitmaps false  # gc of a bare partial repository fails otherwise
  # Set up front, so that slots do not race to write them (sparse-checkout set would do it).
  git -C "$repo" config core.repositoryFormatVersion 1
  git -C "$repo" config extensions.worktreeConfig true
  git -C "$repo" config --unset core.bare
  git -C "$repo" config --worktree core.bare true
  fetch "$repo"
}

fetch() { locked "$1" git -C "$1" fetch -q --prune --no-recurse-submodules origin; }

# Initialise and update the submodules inside the cone. Objects come from one full mirror per submodule,
# next to the shared repository, borrowed through alternates.
submodules() {
  local repo=$1 slot=$2 name path url ref
  [[ -f "$slot/.gitmodules" ]] || return 0
  git -C "$slot" config -f .gitmodules --get-regexp '^submodule\..*\.path$' | while read -r name path; do
    name=${name#submodule.}; name=${name%.path}
    # Outside the cone: the gitlink has the skip-worktree bit (tag S). Not in the tree: no entry.
    [[ "$(git -C "$slot" ls-files -t -- "$path")" == H* ]] || continue
    locked "$repo" git -C "$slot" submodule --quiet init -- "$path"
    url=$(git -C "$slot" config "submodule.$name.url")
    ref="$repo/taskplan-submodules/$(printf %s "$url" | sha256sum | cut -c1-16).git"
    locked "$repo" bash -c '[[ -d "$2" ]] || { git clone -q --bare "$1" "$2.tmp" && mv "$2.tmp" "$2"; }' _ "$url" "$ref"
    git -C "$slot" submodule --quiet update --force --reference "$ref" -- "$path"
  done
}

provision() {
  local repo=$1 slot=$2 base=$3; shift 3
  # --no-checkout first: a plain worktree add would download and write the whole tree before the cone is set.
  locked "$repo" git -C "$repo" worktree add -q --detach --no-checkout "$slot" "origin/$base"
  if (( $# )); then git -C "$slot" sparse-checkout set --cone "$@"; fi
  git -C "$slot" checkout -q --detach "origin/$base"
  submodules "$repo" "$slot"
}

clean() {
  local repo=$1 slot=$2 base=$3 p; shift 3
  local keep=()
  for p in "$@"; do keep+=(-e "$p"); done
  fetch "$repo"
  git -C "$slot" reset -q --hard
  git -C "$slot" checkout -q --detach "origin/$base"
  submodules "$repo" "$slot"
  git -C "$slot" submodule --quiet foreach --recursive 'git reset -q --hard'
  # Clean last: a submodule or directory dropped by the new base is untracked only after the checkout.
  git -C "$slot" clean -ffdxq ${keep[@]+"${keep[@]}"}
  # The patterns travel as arguments of a child shell, not through foreach, which would re-parse them.
  git -C "$slot" submodule --quiet foreach --recursive 'pwd' | while read -r p; do
    git -C "$p" clean -ffdxq ${keep[@]+"${keep[@]}"}
  done
}

remove() { locked "$1" git -C "$1" worktree remove --force "$2"; }

cmd=${1:?usage: slot.sh mirror|fetch|provision|clean|remove ...}; shift
case $cmd in mirror|fetch|provision|clean|remove) "$cmd" "$@" ;; *) echo "slot.sh: unknown command $cmd" >&2; exit 2 ;; esac
