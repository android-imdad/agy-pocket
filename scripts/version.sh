#!/bin/sh
# Print the agy-pocket version: the [workspace.package] version in
# mac/Cargo.toml. The Android build reads the same line.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
version=$(awk '
  /^\[workspace\.package\][[:space:]]*$/ { inside = 1; next }
  /^\[/ { inside = 0 }
  inside && $1 == "version" && $2 == "=" { gsub(/"/, "", $3); print $3; exit }
' "$root/mac/Cargo.toml")
if [ -z "$version" ]; then
  echo "version.sh: no [workspace.package] version in mac/Cargo.toml" >&2
  exit 1
fi
echo "$version"
