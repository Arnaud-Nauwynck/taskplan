#!/usr/bin/env bash
# Build the fixture "remotes": a bare monorepo and two bare submodule repositories.
#
#   fixture.sh <dir>     creates <dir>/{mono,common,proto}.git (<dir> must not contain them yet)
#
# Clone them as file://<dir>/mono.git: a plain path ignores --filter. Submodule URLs are relative
# (../common.git), so <dir> can be moved. The content is deterministic.
#
#   services/{api,web,billing,search}/src/pkgNN/fileNNNN.txt, assets/..., .gitignore
#   libs/common          submodule -> common.git
#   services/api/proto   submodule -> proto.git
#
# Env: FILES (per top directory, default 40), FILE_LINES (default 20), COMMITS (default 5).
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
. "$here/env.sh"
dir=${1:?usage: fixture.sh <dir>}
FILES=${FILES:-40} FILE_LINES=${FILE_LINES:-20} COMMITS=${COMMITS:-5}
mkdir -p "$dir"
dir=$(cd "$dir" && pwd)

# bare <name>: create a bare repository that accepts partial clones.
bare() {
  [[ ! -e "$dir/$1.git" ]] || { echo "fixture.sh: $dir/$1.git already exists" >&2; exit 1; }
  git init -q --bare "$dir/$1.git"
  git -C "$dir/$1.git" config uploadpack.allowFilter true
  git -C "$dir/$1.git" config uploadpack.allowAnySHA1InWant true
}

# generate <seed> <gitlinks 0|1> <top dirs>: a git fast-import stream. The first commit adds every file,
# each later commit rewrites about 1% of them.
generate() {
  awk -v seed="$1" -v links="$2" -v dirs="$3" -v files="$FILES" -v lines="$FILE_LINES" -v commits="$COMMITS" \
      -v common="${COMMON_SHA:-}" -v proto="${PROTO_SHA:-}" '
    function data(s) { printf "data %d\n%s\n", length(s), s }
    function text(   i, s) {
      s = ""
      for (i = 0; i < lines; i++) s = s sprintf("%08x %08x %08x %08x\n", rand() * 2^31, rand() * 2^31, rand() * 2^31, rand() * 2^31)
      return s
    }
    function file(d, f) { printf "M 100644 inline %s/pkg%02d/file%04d.txt\n", d, f % 50, f; data(text()) }
    BEGIN {
      srand(seed); n = split(dirs, dir, " ")
      for (c = 1; c <= commits; c++) {
        printf "commit refs/heads/main\ncommitter fixture <fixture@example.invalid> %d +0000\n", 1700000000 + c * 3600
        data("commit " c)
        if (c == 1) {
          for (d = 1; d <= n; d++) for (f = 1; f <= files; f++) file(dir[d], f)
          print "M 100644 inline .gitignore"; data("node_modules/\n.m2/\ntarget/\n*.log\n")
          if (links) {
            print "M 100644 inline .gitmodules"
            data("[submodule \"common\"]\n\tpath = libs/common\n\turl = ../common.git\n[submodule \"proto\"]\n\tpath = services/api/proto\n\turl = ../proto.git\n")
            print "M 160000 " common " libs/common"
            print "M 160000 " proto " services/api/proto"
          }
        } else {
          for (k = 0; k < files * n / 100 + 1; k++) file(dir[1 + int(rand() * n)], 1 + int(rand() * files))
        }
        print ""
      }
    }' | git -C "$dir/$4.git" fast-import --quiet
}

bare common; generate 1 0 "src" common
bare proto; generate 2 0 "src" proto
COMMON_SHA=$(git -C "$dir/common.git" rev-parse main)
PROTO_SHA=$(git -C "$dir/proto.git" rev-parse main)
bare mono
generate 3 1 "services/api/src services/web/src services/billing/src services/search/src assets" mono
for r in common proto mono; do git -C "$dir/$r.git" repack -adq; done
echo "$dir"
