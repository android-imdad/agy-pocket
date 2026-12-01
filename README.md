# agy-pocket

Answer your Mac's `agy` sessions from your Android phone.

`agy` is the command-line agent of Google Antigravity. When it stops to ask
something ("Run this command?", a question with options, "Trust this
folder?"), agy-pocket puts the question on your phone as a notification. Tap
an answer and it reaches agy as if you had typed it. The phone shows the
session as a chat: your prompts, agy's replies and its tool calls, with a box
for sending agy its next prompt. A live copy of the terminal, with a keys
bar, is one tap away.

## How it works

```
+-- Terminal on the Mac ---------------+
| $ agy                                |
|   -> agy-pocket run                  |
|      -> agy, unmodified, in a PTY    |
+--------------------------------------+
                    | Unix socket
+-- Menu bar on the Mac ---------------+
| agy-pocket.app: daemon on port 47347 |
+--------------------------------------+
                    | TLS 1.3 WebSocket, pinned certificate,
                    | local network or Tailscale
+-- Android phone ---------------------+
| agy-pocket: notifications, the       |
| session as a chat with prompt cards, |
| terminal mirror one tap away         |
+--------------------------------------+
```

A shell function sends every `agy` you type through `agy-pocket run`. That
starts the real agy in a pseudo-terminal and copies everything to your
terminal byte for byte, so agy looks and behaves as usual. The wrapper reads
agy's screen to spot prompt cards and the end of each turn, and reports them
to the menu-bar app. From the same screen it rebuilds the conversation that
the phone shows as a chat ([docs/chat.md](docs/chat.md)). The app sends all
this to your paired phones over a TLS WebSocket and types the phone's answers
back into agy.

## Install

Download both files from the
[latest release](https://github.com/android-imdad/agy-pocket/releases/latest).

On the Mac (Apple silicon or Intel), open `agy-pocket-X.Y.Z.dmg`, drag
`agy-pocket` to Applications, and open it from there. It puts an icon in the
menu bar and has no Dock icon. The app is signed with a Developer ID and
notarized by Apple.

On the phone (Android 10 or later), download `agy-pocket-X.Y.Z.apk` and open
it. The first time, Android asks you to allow installs from your browser or
file manager; allow it, then install.

## Verify your download

The release has a SHA-256 checksum for each file. In the folder that holds
the downloads and `SHA256SUMS.txt`:

```sh
shasum -a 256 -c SHA256SUMS.txt
```

The APK is signed with the agy-pocket release key. The SHA-256 fingerprint of
its certificate is:

```
68:D8:30:E9:5A:7B:C6:D1:9D:6F:C6:62:6F:27:08:AE:C9:E2:32:DC:DE:D8:5D:71:A0:D1:73:8B:09:9D:94:C5
```

`apksigner` (in the Android SDK's build-tools) prints it in lower case without
the colons. Compare its "SHA-256 digest" line:

```sh
apksigner verify --print-certs agy-pocket-X.Y.Z.apk
# Signer #1 certificate SHA-256 digest: 68d830e95a7bc6d19d6fc6626f2708aec9e232dcded85d71a0d1738b099d94c5
```

On the Mac, once the app is in Applications:

```sh
spctl -a -vv /Applications/agy-pocket.app
codesign -dv --verbose=2 /Applications/agy-pocket.app
```

`spctl` should say `accepted`, `source=Notarized Developer ID` and
`origin=Developer ID Application: Imdad Ismail (F5T725V9YP)`. `codesign`
should list `Authority=Developer ID Application: Imdad Ismail (F5T725V9YP)`
and `TeamIdentifier=F5T725V9YP`. If the team ID is different, the app is not
a build from this project. The checks for the disk image itself are in
[docs/release.md](docs/release.md#verifying-the-artifacts).

## First run

1. On the Mac, open the agy-pocket menu and choose
   `Install shell integration`. It adds a short `agy` function to `~/.zshrc`
   and keeps a backup as `~/.zshrc.agy-pocket.bak`. If the app is ever gone,
   the function runs the real agy.
2. Choose `Pair new phone…`. A window shows a QR code.
3. On the phone, open agy-pocket, allow notifications, tap `Pair a Mac` and
   scan the code. Without a camera, copy the link from the window and paste
   it into the app.
4. Open a new terminal and run `agy` as usual.

To pair, the phone has to reach the Mac: on the same Wi-Fi, or on the same
Tailscale network. When the app asks, let agy-pocket run in the background,
so prompts arrive on time while the phone sleeps.

`Open at login` in the menu starts agy-pocket when you log in (macOS 13 or
later).

## Away from home

agy-pocket talks to your Mac directly, on your local network or over
[Tailscale](https://tailscale.com/). With Tailscale on the Mac and the phone,
signed in to the same tailnet, the phone reaches the Mac from anywhere. It
learns the Mac's addresses each time it connects and tries them all at once,
and it finds the Mac again when it moves between Wi-Fi and mobile data.

Some phones stop background apps aggressively. If prompts arrive late, see
[the battery settings for your phone](docs/m2-device-test.md#phone-asleep).

## What leaves your Mac

- agy talks to Google exactly as it does without agy-pocket. agy-pocket runs
  it unmodified: no added flags, settings or hooks, and the same environment.
- agy-pocket on the Mac talks only to the phones you paired, which connect to
  it, plus one update check a day: an HTTPS request to `api.github.com` for
  the latest release. A test build, whose version has a suffix such as
  `-rc.1`, asks for the list of recent releases instead, so it also hears
  about newer test builds. GitHub sees your IP address, as with any web
  request. The only data agy-pocket adds is its version, in the `User-Agent`
  header. Turn it off with `Check for updates automatically` in the menu.
- A session's terminal screen and its chat go only to paired phones, while
  they have that session open. The chat stays in memory on the Mac and on the
  phone, and is never written to disk.
- The phone talks to your Macs, and to `api.github.com` for its own update
  check, which works the same way as the Mac's, for test builds too: GitHub
  sees the phone's IP address, and the only data agy-pocket adds is its
  version in the `User-Agent`. Turn it off in the Macs screen's menu.

There is no account, cloud relay, telemetry or analytics. Neither app
downloads or installs an update: they tell you a new release exists and open
its page.

## Limitations

- Only zsh: the shell integration goes into `~/.zshrc`.
- A session lives in its terminal window. Closing the window ends agy, and
  the phone can't keep it going.
- You can't start a new agy session from the phone. It answers sessions you
  started on the Mac.
- agy's inline rendering mode (its default when `altScreenMode` is not
  `always`) and very narrow terminals are untested. So are agy prompts not
  seen during development, such as file edits, MCP tools and multi-question
  forms. An unrecognised prompt still raises "Needs input" with the bottom of
  the screen, and you can answer it with the keys bar.
- The chat is rebuilt from what agy draws on screen. Tool output that agy
  keeps collapsed, as it does by default, isn't in it. Headings, tables and
  links, which the chat doesn't format, show as agy drew them.
  [docs/chat.md](docs/chat.md) has the details.
- The phone's `/` list has only the commands agy 1.5.20 ships with, not your
  own skills and commands; type those in full.
- An `agy` started while the menu-bar app was not running stays unconnected
  until you start it again.
- The phone must reach the Mac directly: the same network, or Tailscale.

## Terms

agy-pocket runs the unmodified official agy CLI in a terminal wrapper.
Google's Antigravity FAQ says that wrapping the agy CLI in third-party apps is
"not supported under consumer plans". Check the terms for your plan, and use
agy-pocket at your own risk.

agy-pocket is not affiliated with or endorsed by Google. Antigravity is
Google's product.

## Building from source

You need Rust (stable) on macOS, and JDK 17 with the Android SDK (platform 35)
for the app. The universal Mac build also needs
`rustup target add x86_64-apple-darwin` (or `aarch64-apple-darwin` on an
Intel Mac).

```sh
(cd mac && cargo build --release)            # mac/target/release/agy-pocket
mac/target/release/agy-pocket app            # the menu-bar app, from a terminal
mac/packaging/package.sh                     # agy-pocket.app and an ad-hoc-signed DMG
(cd android && ./gradlew assembleDebug)      # android/app/build/outputs/apk/debug/app-debug.apk
```

`agy-pocket --help` lists the command line, which also covers the menu's
actions (`pair`, `status`, `revoke`, `install-shell`). Tests:
`cargo test` in `mac/` and `./gradlew check` in `android/`.

| Path | Contents |
| --- | --- |
| `mac/core/` | the library: terminal emulator glue, screen classifier, card parser, chat view, session engine, key encoder, protocol types, pairing, update-check logic |
| `mac/agy-pocket/` | the `agy-pocket` binary: wrapper, daemon, menu-bar app |
| `mac/packaging/` | the app bundle, icon, signing, DMG and notarization scripts |
| `android/` | the Kotlin and Jetpack Compose app |
| `protocol/PROTOCOL.md` | the messages between the phone, the Mac app and the wrapper |
| `docs/release.md` | versions, signing secrets, cutting and checking a release |
| `docs/m1-device-test.md`, `docs/m2-device-test.md` | on-device test checklists |

## Security and license

To report a vulnerability, see [SECURITY.md](SECURITY.md). It also sums up how
the phone link is secured.

MIT. See [LICENSE](LICENSE). Changes are in [CHANGELOG.md](CHANGELOG.md).
