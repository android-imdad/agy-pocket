#!/usr/bin/env bash
# Check a built and signed agy-pocket.app without starting the menu bar (no
# port is opened and the real state directory and ~/.zshrc are not touched):
#
#   - the binary is universal (arm64 and x86_64) and runs as a CLI;
#   - it is signed with the hardened runtime and no entitlements;
#   - `install-shell` writes the path of the binary inside the bundle;
#   - the environment reaches agy unchanged under the hardened runtime,
#     DYLD_* variables included (dyld removes them from agy-pocket's own
#     environment; the wrapper passes on what exec got).
#
# Usage: smoke-test.sh PATH/agy-pocket.app
set -euo pipefail

app=${1:?usage: smoke-test.sh PATH/agy-pocket.app}
exe="$app/Contents/MacOS/agy-pocket"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fail() { echo "smoke-test.sh: $*" >&2; exit 1; }

lipo "$exe" -verify_arch arm64 x86_64 || fail "not a universal binary"
echo "ok: $(lipo -info "$exe")"

"$exe" --help >/dev/null || fail "--help failed"
echo "ok: runs as a CLI"

flags=$(codesign -d --verbose=2 "$exe" 2>&1 | sed -n 's/.*flags=\([^ ]*\).*/\1/p')
case "$flags" in
  *runtime*) echo "ok: hardened runtime ($flags)" ;;
  *) fail "no hardened runtime: $flags" ;;
esac
codesign -d --entitlements - --xml "$exe" 2>/dev/null > "$tmp/ent.plist"
if grep -q "<key>" "$tmp/ent.plist"; then
  fail "unexpected entitlements: $(cat "$tmp/ent.plist")"
fi
echo "ok: no entitlements"

# Shell integration: a scratch zshrc, never the real one.
"$exe" install-shell --zshrc "$tmp/zshrc" >/dev/null
real=$(cd "$(dirname "$exe")" && pwd -P)/agy-pocket
grep -qF "if [ -x \"$real\" ]; then \"$real\" run -- \"\$@\"" "$tmp/zshrc" \
  || fail "install-shell did not write the bundle path $real"
echo "ok: shell integration runs $real"

# Environment pass-through. A small C program prints its environment; it is
# not an Apple platform binary, so dyld leaves its DYLD_* variables alone.
printf '#include <stdio.h>\nextern char **environ;\nint main(void){for(char **e=environ;*e;e++)puts(*e);return 0;}\n' > "$tmp/penv.c"
cc -o "$tmp/penv" "$tmp/penv.c"
env_vars=(HOME="$tmp" PATH=/usr/bin:/bin LANG=en_US.UTF-8
  DYLD_FALLBACK_LIBRARY_PATH=/nonexistent AGY_POCKET_SMOKE='a b "c"'
  __CF_USER_TEXT_ENCODING=0x0:0x8000100:0x0)
env -i "${env_vars[@]}" "$tmp/penv" | sort > "$tmp/direct"
# No daemon at this socket: the wrapper execs agy directly.
env -i "${env_vars[@]}" "$exe" run --socket "$tmp/no-daemon.sock" --no-caffeinate \
  --agy "$tmp/penv" -- | sort > "$tmp/wrapped"
grep -q '^DYLD_FALLBACK_LIBRARY_PATH=' "$tmp/direct" || fail "test setup: no DYLD variable"
diff -u "$tmp/direct" "$tmp/wrapped" || fail "the environment changed on the way to agy"
echo "ok: environment reaches agy unchanged ($(wc -l < "$tmp/direct" | tr -d ' ') variables)"
