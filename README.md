# agy-pocket

Answer your Mac's `agy` (Google Antigravity CLI) sessions from an Android
phone.

A shell function sends every `agy` through `agy-pocket run`, which starts the
unmodified agy in a PTY and mirrors it to your terminal byte for byte. The
wrapper watches agy's screen for prompt cards and the end of each turn, and
reports them to the agy-pocket menu-bar app, which sends them to paired phones
over a pinned TLS 1.3 WebSocket, on your LAN or over Tailscale. The phone
shows a notification, the prompt card and a live mirror of the terminal, and
sends your answer back as keystrokes. agy-pocket itself makes no outbound
connections and has no telemetry (agy still talks to Google as usual).

Status: M2. M1 was the LAN loop. M2 adds Tailscale and changing networks,
several phones and Macs, and sessions that survive a restart of the Mac app.
The on-device checklists are [`docs/m1-device-test.md`](docs/m1-device-test.md)
and [`docs/m2-device-test.md`](docs/m2-device-test.md).

## Build

```sh
export PATH="/opt/homebrew/opt/rustup/bin:$HOME/.cargo/bin:$PATH"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools

(cd mac && cargo build --release)              # mac/target/release/agy-pocket
(cd android && ./gradlew assembleDebug)        # android/app/build/outputs/apk/debug/app-debug.apk
```

## Run

```sh
mac/target/release/agy-pocket app              # menu-bar app and daemon
```

From the menu, choose `Install shell integration`, then `Pair new phone…`,
and scan the code with the app. Open a new terminal and run `agy` as usual.
`agy-pocket daemon`, `pair`, `status` and `revoke` do the same from a
terminal.

| Path | Contents |
| --- | --- |
| `mac/core/` | library: emulator glue, screen classifier, card parser, session engine, key encoder, protocol types, pairing, shell integration |
| `mac/agy-pocket/` | the `agy-pocket` binary: wrapper, daemon, menu-bar app |
| `mac/fixtures/agy-1.5.20/` | recorded agy sessions, replayed in the tests |
| `mac/tools/capture/` | the Phase 0 PTY capture tool |
| `android/` | Kotlin + Jetpack Compose app |
| `protocol/PROTOCOL.md` | the v1 message format both sides implement |
| `docs/` | toolchain notes, the agy prompt spike, the M1 and M2 device tests |

License: MIT.
