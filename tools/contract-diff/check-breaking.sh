#!/usr/bin/env sh
# Fails if any published API spec breaks compatibility with a base git ref (conventions §9).
#
#   sh tools/contract-diff/check-breaking.sh <base-ref>
#
# Checks every product spec, contracts/<product>/v<N>/*.yaml (contracts/common is a library of
# components, covered through the product specs that reference it):
#   - a spec on the base ref must still exist: a published major version is never deleted;
#   - it must have no breaking change: a breaking change goes into a new contracts/<product>/v<N+1>/
#     file, with an ADR (that part is reviewed, not enforced here);
#   - a spec only on the head is new and has nothing to break.
#
# The base ref's contracts/ folder is extracted to a temporary directory and both versions are compared
# as files on disk, so relative $refs (to contracts/common/v1/common.yaml) resolve on each side to that
# side's version. A change to common.yaml alone is therefore caught through every spec that uses it.
# Needs oasdiff on the PATH (installed by the CI workflow).
set -eu

if [ "$#" -ne 1 ]; then
  echo "usage: $0 <base-ref>" >&2
  exit 2
fi
base_ref=$1

# The only case with nothing to compare: a push that created the branch (GitHub sends all zeros).
# Anything else that can't be resolved (a typo, an empty value, a force-pushed-away commit) fails.
if [ "$base_ref" = "0000000000000000000000000000000000000000" ]; then
  echo "No base commit (new branch): nothing to compare against."
  exit 0
fi

root=$(git rev-parse --show-toplevel)
if ! git -C "$root" cat-file -e "$base_ref^{commit}" 2>/dev/null; then
  echo "x    base ref '$base_ref' not found" >&2
  exit 1
fi

base_dir=$(mktemp -d)
trap 'rm -rf "$base_dir"' EXIT
git -C "$root" archive "$base_ref" contracts | tar -x -C "$base_dir"

# Product specs (not contracts/common), as paths relative to the repository root.
list_specs() {
  (cd "$1" && find contracts -path 'contracts/common' -prune -o -path 'contracts/*/v*/*.yaml' -print) | sort
}

# Where oasdiff's defaults are stricter than our rules: a new value in a response enum is additive
# (docs/conventions.md: clients must tolerate unknown enum values), so it is a warning, not an error.
levels="$root/tools/contract-diff/severity-levels.txt"

status=0

for spec in $(list_specs "$base_dir"); do
  if [ ! -f "$root/$spec" ]; then
    echo "x    $spec was deleted. A published major version stays; add v<N+1> next to it instead."
    status=1
  elif oasdiff breaking "$base_dir/$spec" "$root/$spec" --fail-on ERR --severity-levels "$levels"; then
    echo "ok   $spec"
  else
    echo "x    $spec has breaking changes. Make them additive, or publish a new major version with an ADR."
    status=1
  fi
done

for spec in $(list_specs "$root"); do
  [ -f "$base_dir/$spec" ] || echo "new  $spec (not on $base_ref, nothing to break)"
done

exit "$status"
