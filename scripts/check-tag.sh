#!/bin/sh
# Usage: check-tag.sh vX.Y.Z[-suffix]
#
# Fails unless the tag is "v" plus the committed version (scripts/version.sh).
# Prints `version=X.Y.Z[-suffix]` and `prerelease=true|false`, ready to append
# to $GITHUB_OUTPUT. A tag with a suffix (-rc.1, -beta.2) is a prerelease.
set -eu
tag=${1:?usage: check-tag.sh vX.Y.Z[-suffix]}
here=$(cd "$(dirname "$0")" && pwd)
committed=$("$here/version.sh")
case "$tag" in
  v*) from_tag=${tag#v} ;;
  *) echo "check-tag.sh: tag $tag does not start with v" >&2; exit 1 ;;
esac
if ! printf '%s\n' "$from_tag" | grep -Eq '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$'; then
  echo "check-tag.sh: $tag is not vMAJOR.MINOR.PATCH[-suffix] (MINOR and PATCH below 100)" >&2
  exit 1
fi
if [ "$from_tag" != "$committed" ]; then
  echo "check-tag.sh: tag $tag does not match the committed version $committed (mac/Cargo.toml)" >&2
  exit 1
fi
case "$from_tag" in
  *-*) prerelease=true ;;
  *) prerelease=false ;;
esac
echo "version=$from_tag"
echo "prerelease=$prerelease"
