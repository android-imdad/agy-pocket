#!/usr/bin/env bash
# Make the disk image: agy-pocket.app and an Applications link, compressed
# (UDZO). hdiutil only.
#
# Usage: make-dmg.sh PATH/agy-pocket.app OUT.dmg
set -euo pipefail

app=${1:?usage: make-dmg.sh APP OUT.dmg}
out=${2:?usage: make-dmg.sh APP OUT.dmg}

staging=$(mktemp -d)
trap 'rm -rf "$staging"' EXIT
# ditto keeps the signature, the stapled ticket and extended attributes.
ditto "$app" "$staging/$(basename "$app")"
ln -s /Applications "$staging/Applications"

rm -f "$out"
# hdiutil sometimes fails with "Resource busy" on CI runners; try again.
for attempt in 1 2 3 4 5; do
  if hdiutil create -volname agy-pocket -srcfolder "$staging" -fs HFS+ \
      -format UDZO -imagekey zlib-level=9 -ov "$out"; then
    break
  fi
  if [ "$attempt" = 5 ]; then
    echo "make-dmg.sh: hdiutil create failed" >&2
    exit 1
  fi
  sleep $((attempt * 3))
done
hdiutil verify "$out"
