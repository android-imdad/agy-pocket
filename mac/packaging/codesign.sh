#!/usr/bin/env bash
# Sign agy-pocket.app (hardened runtime) or a .dmg, then verify the signature.
#
# No entitlements. The menu bar's web view runs JavaScript in WebKit's own
# processes (no JIT entitlement); the app is not sandboxed, so listening for
# phones and the update check need no network entitlement. The hardened
# runtime makes dyld drop DYLD_* variables from agy-pocket's environment, but
# the wrapper hands agy the environment exec passed, DYLD_* included
# (mac/agy-pocket/src/exec_env.rs), so none is needed for that either.
# smoke-test.sh checks both.
#
# Usage: codesign.sh PATH.app | PATH.dmg
#
# Environment:
#   MACOS_SIGN_IDENTITY  the "Developer ID Application: ..." identity (its name
#                        or SHA-1). Unset or "-" signs ad hoc, for local builds.
#   MACOS_KEYCHAIN       a keychain to look for the identity in (CI)
set -euo pipefail

target=${1:?usage: codesign.sh PATH.app|PATH.dmg}
identity=${MACOS_SIGN_IDENTITY:--}

args=(--force --sign "$identity")
if [ "$identity" != "-" ]; then
  # A secure timestamp is required for notarization; Apple's timestamp server
  # does not sign ad-hoc signatures.
  args+=(--timestamp)
fi
if [ -n "${MACOS_KEYCHAIN:-}" ]; then
  args+=(--keychain "$MACOS_KEYCHAIN")
fi

case "$target" in
  *.app)
    codesign "${args[@]}" --options runtime "$target"
    codesign --verify --deep --strict --verbose=2 "$target"
    ;;
  *.dmg)
    codesign "${args[@]}" "$target"
    codesign --verify --strict --verbose=2 "$target"
    ;;
  *)
    echo "codesign.sh: expected an .app or a .dmg, got $target" >&2
    exit 2
    ;;
esac
if [ "$identity" = "-" ]; then
  echo "signed $target ad hoc (no Developer ID identity in MACOS_SIGN_IDENTITY)"
else
  echo "signed $target with the given Developer ID identity"
fi
