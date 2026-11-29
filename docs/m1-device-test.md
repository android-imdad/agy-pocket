# M1 device test

A checklist for running agy-pocket M1 with a real phone on home Wi-Fi. Each
step says what to do and what should happen. Note the step number and what
you saw when something differs.

## Before you start

- The Mac and the phone are on the same Wi-Fi. Guest networks and networks
  with client isolation block phone-to-Mac traffic.
- The phone runs Android 10 (API 29) or later, with USB debugging on, or you
  have another way to copy an APK to it.
- `agy` 1.5.x works in a normal terminal on the Mac and is signed in.
- Pick a scratch folder for the test, for example `~/agy-pocket-test`. Only
  approve harmless commands in it.

Install both sides from a release, or build them from source.

To install a release, open `agy-pocket-X.Y.Z.dmg` from the
[latest release](https://github.com/android-imdad/agy-pocket/releases/latest),
drag agy-pocket to Applications and open it from there. Install `agy-pocket-X.Y.Z.apk` on the phone: open it on the phone
and allow installs from your browser or file manager, or run
`adb install -r agy-pocket-X.Y.Z.apk`. Where this checklist runs
`mac/target/release/agy-pocket`, use
`/Applications/agy-pocket.app/Contents/MacOS/agy-pocket` instead.

To build from source instead, run on the Mac:

```sh
cd agy-pocket
export PATH="/opt/homebrew/opt/rustup/bin:$HOME/.cargo/bin:$PATH"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
(cd mac && cargo build --release)
(cd android && ./gradlew assembleDebug)
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

A release APK and a debug APK are signed with different keys, so one can't
install over the other. Uninstall the app first (this forgets its pairings).

## 1. Start the Mac app

1. Open agy-pocket from Applications, or, built from source, run
   `mac/target/release/agy-pocket app` in a terminal and leave it running.
   - A small phone-shaped icon appears in the menu bar. No Dock icon.
   - The first time, macOS may ask whether `agy-pocket` may accept incoming
     network connections. Choose `Allow`. If you deny it, the phone cannot
     connect (fix it in System Settings > Network > Firewall).
2. Open the menu.
   - The first row reads `agy-pocket · port 47347 · 0 of 0 phones connected`.
   - `Sessions (0)` shows `No agy sessions running`.
   - `Paired phones` shows `No paired phones`.

## 2. Install the shell integration

1. Menu > `Install shell integration`.
   - `~/.zshrc` now ends with a block between `# >>> agy-pocket >>>` and
     `# <<< agy-pocket <<<` that defines an `agy` function.
   - `~/.zshrc.agy-pocket.bak` holds your previous `.zshrc`.
   - In the menu, `Install shell integration` is now greyed out and
     `Remove shell integration` is enabled.
2. Open a new terminal tab and run `type agy`.
   - It says `agy is a shell function`.
   - If zsh prints `defining function based on alias`, `.zshrc` also has an
     `alias agy=...`. Remove the alias and open a new tab.
   - The function points at the absolute path of the `agy-pocket` binary:
     `/Applications/agy-pocket.app/Contents/MacOS/agy-pocket` for the app.
     If the binary is moved or deleted, `agy` falls back to the real agy.

## 3. Install and open the phone app

1. Open agy-pocket on the phone.
   - Android asks for notification permission (Android 13+). Allow it.
   - The Macs screen says `No Macs paired yet`. The battery-optimisation
     banner does not show yet: it appears once a Mac is paired (step 4).

## 4. Pair

1. On the Mac: menu > `Pair new phone…`.
   - A window shows a QR code, the same link as text, and `Expires in 9:59`
     counting down.
2. On the phone: `Pair a Mac`, allow the camera, point it at the QR code.
   - The phone shows `Paired with <Mac name>` and returns to the Macs list,
     where the Mac shows `Connected (<address>)`.
   - A low-priority notification `Connected to 1 Mac` stays in the shade.
   - The Macs screen now shows a banner offering to let agy-pocket run in
     the background (battery optimisation). Tap `Allow` and confirm.
   - On the Mac, the menu's first row reads `1 of 1 phone connected`, and
     `Paired phones` lists the phone.
3. Paste fallback (optional): menu > `Pair new phone…` again, `Copy`, send the
   link to the phone (for example in a note), and paste it into `Pairing link`
   on the Pair screen. This pairs the phone a second time, as another device.
   Revoke the extra entry in step 13.
4. Token checks (optional): scan an already-used code. The phone says
   `This pairing code was already used`. Wait for a code to expire (10
   minutes) and scan it. The phone says it expired.

## 5. New session

1. In the new terminal tab: `cd ~/agy-pocket-test && agy`.
   - agy looks and behaves as it does without agy-pocket: colours, keys,
     mouse and window resizing all work.
   - The phone shows a `New session: agy-pocket-test` notification. Tapping
     it opens the session.
   - If the folder is new to agy, its trust dialog appears first, and a
     `Needs input` notification replaces the `New session` one: the app keeps
     one notification per session. Answer it on the Mac or with the phone's
     `Yes, I trust this folder` button. As usual, agy then adds the folder to
     its trusted folders in its own settings.
   - The Mac menu > `Sessions (1)` lists `agy-pocket-test · idle`.

## 6. Switch agy to Default mode

agy starts in Auto mode, which approves most commands without asking. To get
approval cards, switch the session to Default mode (this changes the session
only, not agy's settings):

1. Tap the session on the phone, then `Shift-Tab` twice on the keys bar.
   - On the Mac, the status line under the input box loses its `auto` /
     `plan` label.

## 7. Approve a command from the phone

1. Lock the phone.
2. In agy, type `Run \`echo hello\` in the terminal.` and press Enter.
   - Within about a second of agy's card appearing, the phone shows a
     high-priority `Needs input` notification. On the lock screen it shows
     the full prompt: `Run this command?`, the command and the options.
3. Tap the notification.
   - The app opens that session: the prompt card on top (title `Command`,
     question, a collapsible detail with `echo hello`, one button per option),
     the terminal mirror below it, then the keys bar and the text box.
4. Tap `Yes, run command`.
   - On the Mac, agy runs `echo hello` at once.
   - The card disappears on the phone and the `Needs input` notification goes
     away.
   - When agy's turn ends, the phone shows a `Finished` notification.

## 8. Deny a command from the phone

1. From the phone's text box, send `Run \`echo bye\` in the terminal.`
   - The prompt appears in agy on the Mac and is submitted.
2. When the card arrives, tap `No, cancel`.
   - agy shows `User declined the tool call` and `Interrupted · What should
     Antigravity CLI do instead?`. This is agy's normal reaction to a denial.
   - The phone gets a `Finished` notification.

## 9. Answer a question with free text

1. In agy, type `Before doing anything, ask me which colour I prefer using
   your question tool, then stop` and press Enter.
   - The phone shows `Needs input`. The card lists the colours and
     `Write-in...`, plus a `Your answer` field.
2. Type `Teal` into `Your answer` and tap `Send answer`.
   - On the Mac, agy opens its `Your answer:` box, `Teal` appears in it, and
     it is submitted.
   - agy replies that you prefer Teal, and the phone shows `Finished`.

## 10. Answer at the Mac instead

1. Ask agy to run another harmless command so a card appears, and wait for
   the phone's `Needs input` notification.
2. Answer the card on the Mac keyboard (for example press `1`).
   - The card disappears from the phone and the notification goes away.
3. Two sessions at once: start a second `agy` in another terminal tab and
   trigger a card in each.
   - The phone groups both notifications under the Mac's name.
   - Tapping one of the notifications opens its session. Tapping the
     collapsed group opens the Mac's session list.

## 11. Keys bar, mirror and exit

1. In the session screen, scroll the terminal mirror sideways.
   - It shows agy's whole 120-ish-column screen, with colours.
2. Send a longer prompt, and while agy is working tap `Esc`.
   - agy shows `Interrupted · ...`. No `Finished` notification this time.
3. Tap `Ctrl-C`, then `Ctrl-C` again.
   - agy exits on the Mac and prints its `Resume with -c` hint.
   - The session disappears from the Mac's session list on the phone, and the
     open session screen says `This session has ended.`
   - The terminal on the Mac works normally afterwards (echo, line editing).

## 12. Reconnect and missed events

1. Turn on airplane mode on the phone.
2. On the Mac, start `agy` again in the test folder, then quit it.
3. Turn airplane mode off.
   - Within a few seconds the phone reconnects (the Mac shows `Connected`
     again) and posts the `New session` notification it missed. Alerts that
     no longer apply, such as a card already answered, are not posted.
4. Leave the phone locked for 10+ minutes, then trigger a card on the Mac.
   - The `Needs input` notification still arrives. If it doesn't, note
     whether the battery-optimisation exemption was granted.

## 13. Revoke

1. Mac menu > `Paired phones` > `Revoke <phone>`.
   - The phone shows `This phone was removed on the Mac. Forget this Mac and
     pair again.` and stops connecting.
   - `devices.json` in `~/Library/Application Support/agy-pocket/` no longer
     lists the phone.

## 14. Fallback and cleanup

1. Menu > `Quit agy-pocket`, then run `agy` in a new terminal.
   - agy starts at once, as if agy-pocket were not installed.
2. Menu (restart the app first) > `Remove shell integration`.
   - The block is gone from `~/.zshrc`. In a new terminal, `type agy` shows
     the path to the real agy.

## 15. Network check (optional)

While the app runs and the phone is connected:

```sh
lsof -nP -a -p "$(pgrep -n -f 'agy-pocket( app)?$')" -i
```

The only entries are `TCP *:47347 (LISTEN)` and `ESTABLISHED` connections
from the phone's IP address to port 47347. The one exception is the update
check, about 30 seconds after the app starts and then once a day: a short
connection to port 443 of `api.github.com`. Turn off `Check for updates
automatically` in the menu to rule it out. Nothing else connects out.

## Testing in the Android emulator

The loop also runs in the Android emulator on the Mac, which makes a quick
first check before using a phone.

1. Install an emulator and an Android 15 image, then create a device:

   ```sh
   sdkmanager --sdk_root="$ANDROID_HOME" "emulator" "system-images;android-35;default;arm64-v8a"
   avdmanager create avd -n agy-pocket-test -k "system-images;android-35;default;arm64-v8a" -d pixel_7
   "$ANDROID_HOME/emulator/emulator" -avd agy-pocket-test
   ```

2. Install the app with `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`,
   or the release APK.
3. The emulator reaches the Mac at the Mac's LAN address, the same one a phone
   uses (for example `192.168.1.20:47347`), so pairing links work unchanged.
4. The emulator's camera can't scan the Mac's screen. Pair with the text link
   instead: run `mac/target/release/agy-pocket pair` (or use `Copy` in the
   pairing window), and paste the `agypocket://` link into `Pairing link` on
   the Pair screen.
5. Everything else follows the steps above.

## Known limits in M1

- A wrapper that started before the app is running stays unwrapped: run
  `agy` again after starting the app. If the app quits while agy runs, agy
  keeps running but the phone stops getting events for it.
- Inline rendering mode (agy's default when `altScreenMode` is not
  `always`), very narrow terminals, and agy cards not recorded in Phase 0
  (file edits, MCP tools, multi-question forms) are untested. An unrecognised
  card still raises `Needs input`, with the bottom of the screen as its
  detail, and can be answered with the keys bar.
- `agy-pocket app` runs from a terminal. There is no login item yet.
  (Since 0.1.0 there is `agy-pocket.app`, with Open at login in its menu.)
- The phone connects over Android's default network. On a Wi-Fi network
  without internet access, Android may route through mobile data instead and
  the Mac is unreachable.
- Camera scanning, notifications, the background service, Keystore storage,
  start on boot and network-change handling have only been tested on the JVM
  so far, not on a device. This test is their first run.
