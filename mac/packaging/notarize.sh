#!/usr/bin/env bash
# Notarize an .app (submitted as a zip) or a .dmg with Apple's notary service,
# then staple the ticket to it.
#
# Usage: notarize.sh PATH.app | PATH.dmg
#
# Environment (all required; an App Store Connect API key, Developer role):
#   NOTARY_KEY_PATH   the AuthKey_XXXXXXXXXX.p8 file
#   NOTARY_KEY_ID     its Key ID
#   NOTARY_ISSUER_ID  the Issuer ID of the team's keys
set -euo pipefail

target=${1:?usage: notarize.sh PATH.app|PATH.dmg}
missing=()
for name in NOTARY_KEY_PATH NOTARY_KEY_ID NOTARY_ISSUER_ID; do
  if [ -z "${!name:-}" ]; then missing+=("$name"); fi
done
if [ ${#missing[@]} -gt 0 ]; then
  echo "notarize.sh: missing ${missing[*]}" >&2
  exit 1
fi
if [ ! -f "$NOTARY_KEY_PATH" ]; then
  echo "notarize.sh: NOTARY_KEY_PATH is not a file" >&2
  exit 1
fi
auth=(--key "$NOTARY_KEY_PATH" --key-id "$NOTARY_KEY_ID" --issuer "$NOTARY_ISSUER_ID")

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
case "$target" in
  *.app)
    submit="$tmp/$(basename "$target" .app).zip"
    ditto -c -k --sequesterRsrc --keepParent "$target" "$submit"
    ;;
  *.dmg)
    submit=$target
    ;;
  *)
    echo "notarize.sh: expected an .app or a .dmg, got $target" >&2
    exit 2
    ;;
esac

echo "==> notarytool submit $(basename "$submit") (waits for Apple)"
xcrun notarytool submit "$submit" "${auth[@]}" --wait --timeout 1h \
  --output-format json > "$tmp/result.json"
read -r id status < <(python3 -I -c '
import json, sys
r = json.load(open(sys.argv[1]))
print(r.get("id", ""), r.get("status", ""))' "$tmp/result.json")
echo "submission $id: $status"
if [ "$status" != "Accepted" ]; then
  if [ -n "$id" ]; then
    xcrun notarytool log "$id" "${auth[@]}" || true
  fi
  echo "notarize.sh: Apple did not accept $(basename "$target")" >&2
  exit 1
fi

xcrun stapler staple "$target"
xcrun stapler validate "$target"
