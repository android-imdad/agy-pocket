#!/usr/bin/env bash
# Build, sign, notarize and check the Mac release: agy-pocket-<version>.dmg
# with a universal agy-pocket.app in it.
#
# Usage: package.sh [OUT_DIR]          (default: mac/target/package)
#
# Order: build the app, sign it (hardened runtime), notarize the zipped app and
# staple it, build the DMG from the stapled app, sign the DMG, notarize and
# staple the DMG, then verify. Stapling both lets Gatekeeper check the app
# offline after it is copied out of the DMG.
#
# Environment:
#   MACOS_SIGN_IDENTITY  Developer ID Application identity; unset = ad hoc
#   MACOS_KEYCHAIN       keychain holding that identity (CI)
#   NOTARY_KEY_PATH, NOTARY_KEY_ID, NOTARY_ISSUER_ID
#                        App Store Connect API key; all three or none. Without
#                        them nothing is notarized and the script says so.
#   SKIP_CARGO=1         reuse release binaries already built for both targets
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
mac=$(cd "$here/.." && pwd)
root=$(cd "$mac/.." && pwd)
out=${1:-$mac/target/package}
mkdir -p "$out"
out=$(cd "$out" && pwd)
version=$("$root/scripts/version.sh")
identity=${MACOS_SIGN_IDENTITY:--}
app="$out/agy-pocket.app"
dmg="$out/agy-pocket-$version.dmg"

set_count=0
for name in NOTARY_KEY_PATH NOTARY_KEY_ID NOTARY_ISSUER_ID; do
  if [ -n "${!name:-}" ]; then set_count=$((set_count + 1)); fi
done
case $set_count in
  0) notarize=false ;;
  3) notarize=true ;;
  *) echo "package.sh: set all of NOTARY_KEY_PATH, NOTARY_KEY_ID and NOTARY_ISSUER_ID, or none" >&2
     exit 1 ;;
esac
if $notarize && [ "$identity" = "-" ]; then
  echo "package.sh: notarization needs a Developer ID identity in MACOS_SIGN_IDENTITY" >&2
  exit 1
fi

"$here/build-app.sh" "$out"
echo "==> sign the app"
"$here/codesign.sh" "$app"
if $notarize; then
  echo "==> notarize and staple the app"
  "$here/notarize.sh" "$app"
fi
echo "==> make the DMG"
"$here/make-dmg.sh" "$app" "$dmg"
echo "==> sign the DMG"
"$here/codesign.sh" "$dmg"
if $notarize; then
  echo "==> notarize and staple the DMG"
  "$here/notarize.sh" "$dmg"
fi

echo "==> verify"
codesign --verify --deep --strict --verbose=2 "$app"
codesign --verify --strict --verbose=2 "$dmg"
hdiutil verify "$dmg"
"$here/smoke-test.sh" "$app"
if $notarize; then
  xcrun stapler validate "$app"
  xcrun stapler validate "$dmg"
  spctl -a -vv "$app"
  spctl -a -t open --context context:primary-signature -vv "$dmg"
fi

echo
echo "app: $app"
echo "dmg: $dmg"
shasum -a 256 "$dmg"
if $notarize; then
  echo "Signed with Developer ID, notarized and stapled (app and DMG)."
elif [ "$identity" != "-" ]; then
  echo "NOT NOTARIZED: signed with Developer ID, but NOTARY_KEY_PATH, NOTARY_KEY_ID"
  echo "and NOTARY_ISSUER_ID are not set. Gatekeeper will block it on other Macs."
else
  echo "NOT NOTARIZED: signed ad hoc for local use. Gatekeeper will block it on"
  echo "other Macs. Release builds are signed and notarized in GitHub Actions."
fi
