#!/bin/bash
# Build one scrubbed fixture from an agy-capture session.
#
#   SCRUB_EMAIL=you@example.org make-fixture.sh CAPDIR FIXDIR UPTO [--map FROM=TO]...
#
# UPTO is the output byte offset to cut at (usually the out_off of the input
# that answers the prompt, so the fixture ends with the prompt on screen).
#
# Scrubbing (applied to output bytes, input bytes and metadata):
#   - $HOME                 -> ~   (only where agy prints it whole; changes offsets
#                                   but not layout when it sits inside OSC 8 links)
#   - SCRUB_EMAIL           -> nobody@example.com padded/cut to the same length
#   - $USER (any case)      -> a same-length placeholder ("user1"), so paths such
#                              as /private/tmp/<...>-Users-<user>-... keep their
#                              exact on-screen width
#   - extra --map arguments are passed through (e.g. fragments that agy streamed
#     in pieces, which plain substring replacement cannot see)
set -euo pipefail
cap=$1 fix=$2 upto=$3
shift 3
here=$(cd "$(dirname "$0")" && pwd)
bin="$here/target/release/agy-capture"
user=${SCRUB_USER:-$(whoami)}
same_len() { python3 -c 'import sys; s,n=sys.argv[1],int(sys.argv[2]); print((s*8)[:n])' "$1" "$2"; }
placeholder=$(same_len "user1" ${#user})
upper_user="$(printf '%s' "${user:0:1}" | tr '[:lower:]' '[:upper:]')${user:1}"
upper_ph="$(printf '%s' "${placeholder:0:1}" | tr '[:lower:]' '[:upper:]')${placeholder:1}"
maps=(--map "$HOME=~" --map "$user=$placeholder" --map "$upper_user=$upper_ph")
if [[ -n "${SCRUB_EMAIL:-}" ]]; then
  maps+=(--map "$SCRUB_EMAIL=$(same_len 'nobody@example.com' ${#SCRUB_EMAIL})")
fi
rm -rf "$fix"
"$bin" scrub --src "$cap" --dst "$fix" --upto "$upto" "${maps[@]}" "$@"
"$bin" render --dir "$fix" --cols 120 --rows 40 --at-inputs 1
# Fail loudly if anything identifying survived.
leaks=$(LC_ALL=C grep -a -l -r -i -e "$user" ${SCRUB_EMAIL:+-e "$SCRUB_EMAIL"} "$fix" || true)
if [[ -n "$leaks" ]]; then
  echo "LEAK: scrubbed strings still present in:" >&2
  echo "$leaks" >&2
  exit 1
fi
# agy may stream a path in pieces, so a name split in the bytes can still be
# whole on screen. Scan every file and every frame for a name after /Users/
# or -Users- that is not a placeholder, and for an e-mail address outside
# example.com: the same scan as mac/core/tests/privacy.rs. It prints places
# and lengths, never the text.
if ! cargo run --quiet --manifest-path "$here/../../Cargo.toml" \
  -p agy-pocket-core --example scan_fixture -- "$fix"; then
  echo "LEAK: $fix still shows a name or an address (see above). Map the" >&2
  echo "pieces with --map FROM=TO, run again, and do not commit $fix as it is." >&2
  exit 1
fi
