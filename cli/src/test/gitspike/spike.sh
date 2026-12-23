#!/usr/bin/env bash
# Spike taskplan-98b.4: measure and probe git worktree slots on a shared partial repository.
#
#   spike.sh [workdir]      default: a new temporary directory, removed at the end
#
# "naive" is the recipe first written in PRD-technical.md, "slot.sh" the recommended one.
# Env: FILES, FILE_LINES, COMMITS (see fixture.sh), ROUNDS of the concurrency probes (default 10).
set -uo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
. "$here/env.sh"
export FILES=${FILES:-4000} FILE_LINES=${FILE_LINES:-120} COMMITS=${COMMITS:-100}
ROUNDS=${ROUNDS:-10}
if (( $# )); then mkdir -p "$1"; W=$(cd "$1" && pwd); else W=$(mktemp -d); trap 'rm -rf "$W"' EXIT; fi
cd "$W" || exit 1
URL=file://$W/remote/mono.git
API=(services/api libs)

section() { printf '\n## %s\n' "$*"; }
note() { printf '%-62s %s\n' "$1" "$2"; }
timed() { # timed <label> <command...>
  local label=$1 t0 t1 rc=0; shift
  t0=$(date +%s%N); "$@" >"$W/out.log" 2>&1 || rc=$?; t1=$(date +%s%N)
  note "$label" "$(awk -v n=$((t1 - t0)) 'BEGIN { printf "%.2f s", n / 1e9 }')$( ((rc)) && echo " FAILED rc=$rc: $(grep -m1 -iE 'fatal|error' "$W/out.log")")"
}
first_fatal() { local out; out=$("$@" 2>&1); grep -m1 -i fatal <<<"$out" || echo ok; }
size() { du -sm "$1" | cut -f1; }
missing() { git -C "$1" rev-list --objects --all --missing=print 2>/dev/null | grep -c '^?'; }
push_commit() { # push_commit <n>: n new commits on main, and one new branch each
  local c=$W/pusher i
  [[ -d $c ]] || git clone -q --no-checkout "$URL" "$c"
  for ((i = 0; i < $1; i++)); do
    echo "$RANDOM$RANDOM" >"$W/blob"
    git -C "$c" read-tree HEAD
    git -C "$c" update-index --add --cacheinfo "100644,$(git -C "$c" hash-object -w "$W/blob"),services/api/src/changed.txt"
    git -C "$c" commit -q -m change
    git -C "$c" push -q origin HEAD:main "HEAD:refs/heads/topic-$RANDOM$RANDOM"
  done
}
parallel4() { # parallel4 <command with {}>: run for 1..4 at once, print the number of failures
  local i pids=() bad=0
  for i in 1 2 3 4; do bash -c "${1//\{\}/$i}" >"$W/par.$i.log" 2>&1 & pids+=($!); done
  for i in "${pids[@]}"; do wait "$i" || bad=$((bad + 1)); done
  echo "$bad"
}

section "Fixture"
timed "build fixture" "$here/fixture.sh" "$W/remote"
note "git version / cores" "$(git version | cut -d' ' -f3) / $(nproc)"
note "tracked files / commits" "$(git -C remote/mono.git ls-tree -r main | wc -l) / $(git -C remote/mono.git rev-list --count main)"
note "remote sizes MB (mono, common, proto)" "$(size remote/mono.git) $(size remote/common.git) $(size remote/proto.git)"

section "Full clone per slot"
timed "full clone --recurse-submodules" git clone -q --recurse-submodules --jobs 8 "$URL" full1
note "disk MB per slot" "$(size full1)"
timed "partial sparse clone per slot (no sharing)" bash -c "git clone -q --filter=blob:none --no-checkout '$URL' part1 && git -C part1 sparse-checkout set --cone ${API[*]} && git -C part1 checkout -q main && git -C part1 submodule --quiet update --init --jobs 8"
note "disk MB per slot" "$(size part1)"

section "Naive recipe (clone --mirror, worktree add, sparse-checkout, submodule update)"
timed "clone --mirror --filter=blob:none" git clone -q --mirror --filter=blob:none "$URL" naive.git
note "mirror MB / missing blobs" "$(size naive.git) / $(missing naive.git)"
timed "worktree add --detach (full checkout)" git -C naive.git worktree add -q --detach "$W/naive1" main
note "mirror MB / missing blobs after it" "$(size naive.git) / $(missing naive.git)"
timed "sparse-checkout set" git -C naive1 sparse-checkout set --cone "${API[@]}"
timed "submodule update --init --recursive --jobs 8" git -C naive1 submodule update --init --recursive --jobs 8
note "submodule git dirs" "$(cd naive.git && ls -d worktrees/*/modules/* | tr '\n' ' ')"
timed "slot 2: worktree add + sparse + submodules" bash -c "git -C naive.git worktree add -q --detach $W/naive2 main && git -C naive2 sparse-checkout set --cone ${API[*]} && git -C naive2 submodule update --init --recursive --jobs 8"
note "submodule objects MB per slot" "$(du -sm naive.git/worktrees/naive2/modules | cut -f1)"
timed "slot 3, cone without libs/common" bash -c "git -C naive.git worktree add -q --detach $W/naive3 main && git -C naive3 sparse-checkout set --cone services/web && git -C naive3 submodule update --init --recursive"
note "submodules checked out outside the cone" "$(cd naive3 && ls -d libs/common/src services/api/proto/src 2>/dev/null | tr '\n' ' ')"

section "Hazards of --mirror refspecs"
git -C naive1 checkout -q -b task/kept && git -C naive1 commit -q --allow-empty -m work && git -C naive1 checkout -q --detach
git -C naive.git fetch -q --prune 2>/dev/null
note "slot branch after fetch --prune" "$(git -C naive.git rev-parse -q --verify refs/heads/task/kept >/dev/null && echo kept || echo DELETED)"
note "check out branch main in a slot" "$(first_fatal git -C naive1 checkout -q main)"
git -C remote/mono.git branch feature main; git -C naive.git fetch -q
git -C naive1 checkout -q feature; push_commit 1; git -C remote/mono.git branch -f feature main
note "fetch while a slot has a remote branch checked out" "$(first_fatal git -C naive.git fetch)"
git -C naive1 checkout -q --detach
git -C naive1 branch task/pushed
git -C remote/mono.git branch only-on-remote main
note "plain 'git push' from a slot (dry run)" "$(git -C naive1 push --dry-run 2>&1 | grep -E 'deleted|new branch' | tr -s ' ' | tr '\n' ';')"

section "slot.sh recipe"
timed "create shared repository" "$here/slot.sh" mirror "$URL" "$W/repo.git"
note "repository MB / missing blobs" "$(size repo.git) / $(missing repo.git)"
timed "provision slot 1 (cold: blobs, submodule mirrors)" "$here/slot.sh" provision "$W/repo.git" "$W/s1" main "${API[@]}"
timed "provision slot 2 (warm)" "$here/slot.sh" provision "$W/repo.git" "$W/s2" main "${API[@]}"
timed "provision slot, full tree (cold blobs)" "$here/slot.sh" provision "$W/repo.git" "$W/f1" main
timed "provision slot, full tree (warm)" "$here/slot.sh" provision "$W/repo.git" "$W/f2" main
timed "provision slot, cone without submodules" "$here/slot.sh" provision "$W/repo.git" "$W/s3" main services/web
note "submodules checked out outside the cone" "$(cd s3 && ls -d libs/common/src services/api/proto/src 2>/dev/null | tr '\n' ' ' | grep . || echo none)"
note "slot status clean" "$(git -C s1 status --porcelain | wc -l) changed; submodules: $(git -C s1 submodule status | cut -c1 | sort | uniq -c | tr -s ' ' | tr '\n' ' ')"
note "submodule objects MB per slot" "$(du -sm repo.git/worktrees/s2/modules | cut -f1)"
note "repository MB with 5 slots" "$(size repo.git)"

section "Partial clone: blobs on demand"
note "missing blobs before" "$(missing repo.git)"
old=$(git -C s1 rev-parse HEAD~20 2>/dev/null || git -C s1 rev-parse HEAD~1)
timed "log --oneline (no blob needed)" git -C s1 log --oneline
timed "diff --stat against an old commit" git -C s1 diff --stat "$old" HEAD
f=$(git -C s1 ls-files services/api/src | head -1)
timed "log -p of one file" git -C s1 log -p -- "$f"
note "missing blobs after" "$(missing repo.git)"
mv remote/mono.git remote/off.git
timed "remote down: provision a warm slot" "$here/slot.sh" provision "$W/repo.git" "$W/s4" main "${API[@]}"
timed "remote down: full history diff" git -C s1 log -p --all -- assets
mv remote/off.git remote/mono.git

section "Cleaning"
dirty() { # what a task leaves behind
  local s=$1
  echo x >>"$s/$f"; rm "$s"/services/api/src/pkg01/file0001.txt
  mkdir -p "$s"/{node_modules/a,services/api/node_modules/b,services/api/target,.m2/repo,tmp/node_modules} "$s/libs/common/target" "$s/libs/common/node_modules/c" "$s/nested"
  touch "$s"/{node_modules/a/f,services/api/node_modules/b/f,services/api/target/f,.m2/repo/f,tmp/node_modules/f,tmp/f,build.log} "$s/libs/common/target/f" "$s/libs/common/node_modules/c/f"
  git init -q "$s/nested/repo"; echo y >>"$s/libs/common/$(git -C "$s/libs/common" ls-files | head -1)"
  git -C "$s/libs/common" commit -qam "submodule work"
  git -C "$s" checkout -q -B "task/$(basename "$s")"; git -C "$s" add -A services; git -C "$s" commit -qm "task work"
}
left() { (cd "$1" && { git ls-files -o; git submodule --quiet foreach 'git ls-files -o | sed "s|^|$sm_path/|"'; } | sort | tr '\n' ' '); }
for s in s1 s2; do dirty $s; done
push_commit 1
timed "clean, 1 new upstream commit" "$here/slot.sh" clean "$W/repo.git" "$W/s1" main node_modules .m2
note "at origin/main, status lines" "$([[ $(git -C s1 rev-parse HEAD) == "$(git -C remote/mono.git rev-parse main)" ]] && echo yes || echo NO), $(git -C s1 status --porcelain | wc -l)"
note "kept with cachePaths node_modules .m2" "$(left s1)"
note "task branch kept" "$(git -C repo.git rev-parse -q --verify refs/heads/task/s1 >/dev/null && echo yes || echo NO)"
"$here/slot.sh" clean "$W/repo.git" "$W/s2" main /services/api/node_modules
note "kept with cachePath /services/api/node_modules" "$(left s2)"
timed "clean again, nothing to do" "$here/slot.sh" clean "$W/repo.git" "$W/s1" main node_modules .m2
# New submodule commit, and the superproject moved to it.
git clone -q "file://$W/remote/common.git" common-work; echo new >common-work/new.txt
git -C common-work add . && git -C common-work commit -qm new && git -C common-work push -q origin main
sha=$(git -C common-work rev-parse HEAD); git -C pusher read-tree HEAD
git -C pusher update-index --cacheinfo "160000,$sha,libs/common"; git -C pusher commit -qm bump; git -C pusher push -q origin HEAD:main
echo local >s1/libs/common/new.txt; echo local >>"s1/libs/common/$(git -C s1/libs/common ls-files | head -1)"
timed "clean, submodule moved upstream and dirty in the slot" "$here/slot.sh" clean "$W/repo.git" "$W/s1" main node_modules .m2
note "submodule at the new commit, status lines" "$([[ $(git -C s1/libs/common rev-parse HEAD) == "$sha" ]] && echo yes || echo NO), $(git -C s1 status --porcelain | wc -l)"
timed "clean a full-tree slot, nothing to do" "$here/slot.sh" clean "$W/repo.git" "$W/f1" main

section "Concurrency, 4 slots ($ROUNDS rounds, failures out of $((ROUNDS * 4)))"
bad=0; for ((r = 0; r < ROUNDS; r++)); do push_commit 2; bad=$((bad + $(parallel4 "git -C $W/s{} fetch -q origin"))); done
note "plain git fetch in each slot" "$bad failed: $(cat par.*.log | grep -m1 -iE 'error|fatal')"
bad=0; for ((r = 0; r < ROUNDS; r++)); do push_commit 2; bad=$((bad + $(parallel4 "$here/slot.sh fetch $W/repo.git"))); done
note "slot.sh fetch (flock)" "$bad failed"
bad=0; msg=; for ((r = 0; r < ROUNDS; r++)); do
  for i in 1 2 3 4; do git -C naive.git worktree add -q --detach --no-checkout "$W/n$r.$i" main; done
  git -C naive.git config --remove-section submodule.common 2>/dev/null; git -C naive.git config --remove-section submodule.proto 2>/dev/null
  n=$(parallel4 "cd $W/n$r.{} && git sparse-checkout set --cone ${API[*]} && git checkout -q --detach main && git submodule --quiet update --init")
  bad=$((bad + n)); ((n)) && [[ -z $msg ]] && msg=$(cat par.*.log | grep -m1 -iE 'error|fatal')
done
note "naive sparse + submodule init" "$bad failed: $msg"
bad=0; for ((r = 0; r < ROUNDS; r++)); do
  git -C repo.git config --remove-section submodule.common 2>/dev/null; git -C repo.git config --remove-section submodule.proto 2>/dev/null
  bad=$((bad + $(parallel4 "$here/slot.sh provision $W/repo.git $W/p$r.{} main ${API[*]}")))
done
note "slot.sh provision" "$bad failed"
push_commit 1
timed "4 slot.sh clean at once" parallel4 "$here/slot.sh clean $W/repo.git $W/p0.{} main node_modules"
note "  of which failed" "$(cat out.log)"

section "Removal and maintenance"
note "worktree remove without --force" "$(first_fatal git -C repo.git worktree remove "$W/p1.1")"
timed "slot.sh remove" "$here/slot.sh" remove "$W/repo.git" "$W/p1.1"
timed "gc of the shared repository" git -C repo.git gc -q
note "slots valid after gc" "$(git -C s1 status --porcelain 2>&1 | wc -l) problems; fsck: $(git -C s1 fsck --connectivity-only 2>&1 | grep -cE '^(error|fatal|missing|broken)')"
