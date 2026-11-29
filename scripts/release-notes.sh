#!/bin/sh
# Usage: release-notes.sh X.Y.Z[-suffix]
#
# Print the CHANGELOG.md section for that version: the lines after its
# "## X.Y.Z" heading, up to the next "## " heading. Fails if there is no such
# section or it is empty.
set -eu
version=${1:?usage: release-notes.sh VERSION}
root=$(cd "$(dirname "$0")/.." && pwd)
notes=$(awk -v v="$version" '
  /^## / {
    if (found) exit
    heading = $0
    sub(/^## +\[?/, "", heading)
    sub(/[] ].*$/, "", heading)
    if (heading == v) { found = 1; next }
  }
  found { print }
' "$root/CHANGELOG.md")
# Drop leading and trailing blank lines.
notes=$(printf '%s\n' "$notes" | awk 'NF { started = 1 } started' | awk '
  { lines[NR] = $0 } NF { last = NR }
  END { for (i = 1; i <= last; i++) print lines[i] }')
if [ -z "$notes" ]; then
  echo "release-notes.sh: CHANGELOG.md has no section for $version" >&2
  exit 1
fi
printf '%s\n' "$notes"
