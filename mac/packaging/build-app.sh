#!/usr/bin/env bash
# Build agy-pocket.app: one universal (arm64 + x86_64) binary in a bundle with
# its Info.plist and icon. The bundle is not signed yet (codesign.sh does it).
#
# Usage: build-app.sh OUT_DIR        writes OUT_DIR/agy-pocket.app
#
# Environment:
#   SKIP_CARGO=1        reuse release binaries already built for both targets
#   CARGO_TARGET_DIR    where cargo puts them (default: mac/target)
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
mac=$(cd "$here/.." && pwd)
root=$(cd "$mac/.." && pwd)
out=${1:?usage: build-app.sh OUT_DIR}

version=$("$root/scripts/version.sh")
# LSMinimumSystemVersion. 10.13 is the oldest macOS that tao and wry support
# (through Tauri 2). The arm64 slice needs macOS 11 anyway. "Open at login"
# needs macOS 13 and is greyed out before that.
min_macos=10.13
targets=(aarch64-apple-darwin x86_64-apple-darwin)
target_dir=${CARGO_TARGET_DIR:-$mac/target}

if [ "${SKIP_CARGO:-0}" != 1 ]; then
  for t in "${targets[@]}"; do
    echo "==> cargo build --release --target $t"
    (cd "$mac" && MACOSX_DEPLOYMENT_TARGET=$min_macos \
      cargo build --release --locked --target "$t" -p agy-pocket)
  done
fi

x86="$target_dir/x86_64-apple-darwin/release/agy-pocket"
arm="$target_dir/aarch64-apple-darwin/release/agy-pocket"
# The x86_64 slice must really be built for min_macos (cargo does not always
# relink when MACOSX_DEPLOYMENT_TARGET changes; run cargo clean if this fails).
built_for=$(otool -l "$x86" | awk '
  /LC_VERSION_MIN_MACOSX|LC_BUILD_VERSION/ { inside = 1 }
  inside && ($1 == "version" || $1 == "minos") { print $2; exit }')
if [ "$built_for" != "$min_macos" ]; then
  echo "build-app.sh: $x86 is built for macOS $built_for, not $min_macos" >&2
  exit 1
fi

app="$out/agy-pocket.app"
echo "==> $app"
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
lipo -create -output "$app/Contents/MacOS/agy-pocket" "$arm" "$x86"
lipo "$app/Contents/MacOS/agy-pocket" -verify_arch arm64 x86_64
lipo -info "$app/Contents/MacOS/agy-pocket"

sed -e "s/@VERSION@/$version/g" \
    -e "s/@BUILD_VERSION@/${version%%-*}/g" \
    -e "s/@MIN_MACOS@/$min_macos/g" \
    "$here/Info.plist.in" > "$app/Contents/Info.plist"
plutil -lint "$app/Contents/Info.plist" >/dev/null
printf 'APPL????' > "$app/Contents/PkgInfo"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 -I "$here/make-icon.py" "$tmp/AppIcon.iconset"
iconutil -c icns -o "$app/Contents/Resources/AppIcon.icns" "$tmp/AppIcon.iconset"

echo "built $app (version $version)"
