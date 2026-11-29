# M2 device test

A checklist for the M2 changes on a real phone: Tailscale and changing
networks, two phones and two Macs, forget and revoke, a Mac app restart in the
middle of a session, and a phone that sleeps. Each step says what to do and
what should happen. When something differs, write down the step number and
what you saw.

[M1's checklist](m1-device-test.md) still applies. This one assumes pairing,
notifications and the session screen already work.

## Before you start

- The phone runs the M2 app. Install it over the M1 app; the pairing is kept.
- For section 2, Tailscale runs on the Mac and on the phone, signed in to the
  same tailnet.
- For section 4, a second phone, or the Android emulator (see section 7).
- Use a scratch folder for agy, for example `~/agy-pocket-test`, and only
  approve harmless commands in it.

Install from a release (`agy-pocket-X.Y.Z.dmg` and `agy-pocket-X.Y.Z.apk`
from the
[latest release](https://github.com/android-imdad/agy-pocket/releases/latest),
as in the [M1 checklist](m1-device-test.md#before-you-start)), or build and
install from source:

```sh
cd agy-pocket
export PATH="/opt/homebrew/opt/rustup/bin:$HOME/.cargo/bin:$PATH"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
(cd mac && cargo build --release)
(cd android && ./gradlew assembleDebug)
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Restart the menu-bar app (`Quit agy-pocket`, then open agy-pocket again, or
run `mac/target/release/agy-pocket app`) so the new daemon runs. With the
release app, use `/Applications/agy-pocket.app/Contents/MacOS/agy-pocket`
wherever this checklist runs `mac/target/release/agy-pocket`.

## 1. Home Wi-Fi

1. Open the app on the phone.
   - The Mac's row reads `Connected via Wi-Fi · 192.168.1.20` (your Mac's
     LAN address).
   - The persistent notification reads `Connected to 1 Mac`.
2. Close and reopen the app a few times.
   - The persistent notification still reads `Connected to 1 Mac`. It never
     falls back to `Not connected (0 Macs paired)` while connected.
3. In agy, switch to Default mode (`Shift-Tab` until the mode label is gone),
   then send `Run \`echo hello from the phone > hello.txt\` in the terminal.`
   Open the card on the phone.
   - All four options show without scrolling. Options 2 and 3 are cut to two
     lines and end in `…`.
   - The text box under the keys bar is hidden while the card is open.
   - Long-press option 3: its full text shows. `Show details` shows every
     option in full, and the command.
4. Tap `4. No, cancel`.
   - agy shows `User declined the tool call`, and the phone gets `Finished`.
5. Quit agy (`/exit`, or `Ctrl-C` twice).
   - The session's `Finished` notification disappears from the shade and the
     lock screen.

## 2. Mobile data with Tailscale on

1. With the phone still on Wi-Fi, open the Mac menu and choose `Pair new
   phone…`. Do not scan the code; look at the link under it.
   - `addrs=` lists the LAN address first, then the Tailscale address
     (`100.x.y.z`). The phone learns the same list each time it connects, so
     it already knows the Tailscale address now.
2. Turn Wi-Fi off on the phone and keep Tailscale on.
   - Within a few seconds the row reads `Connected via Tailscale · 100.x.y.z`.
3. Trigger a card in agy and answer it from the phone.
   - The card arrives and the answer reaches agy, as on Wi-Fi.
4. Turn Wi-Fi back on.
   - The row shows Wi-Fi or Tailscale. Both are fine: the phone keeps the
     path that answered first.
5. Turn Tailscale off on the phone while Wi-Fi is still off.
   - The row says the Mac is not reachable and counts down to the next try.
     Turn Tailscale on again and it reconnects.

## 3. Wi-Fi without internet (optional)

Skip this section if you cannot set it up. You need a Wi-Fi network with no
internet access, for example a travel router that is not connected upstream,
with mobile data on.

1. Join the Mac and the phone to that Wi-Fi. Android says it has no internet
   and keeps mobile data as its default.
2. Open the app.
   - The row reads `Connected via Wi-Fi · <the Mac's address on that
     network>`. Before M2, Android sent the connection over mobile data and
     the Mac was unreachable.
   - If it says not reachable, check whether Android still shows the Wi-Fi
     as connected ("Connected, no internet"). The app only watches networks
     and does not ask Android to keep one up.

## 4. Two phones answering one prompt

Pair a second phone (or the emulator) with the same Mac.

1. Trigger a command card in agy.
   - Both phones get `Needs input` and show the card.
2. Tap `1. Yes, run command` on the first phone, then tap any option on the
   second phone right after.
   - agy runs the command once, with the first phone's answer.
   - The second phone says `Already answered on another device or at the
     Mac` and its card goes away.
   - Nothing else is typed into agy: no stray digit shows up in its input box
     or on the next card.
3. Trigger another card, answer it on the Mac keyboard, and tap an option on a
   phone before its card disappears.
   - The phone says `Already answered…` and agy gets nothing from it.

## 5. Forget and revoke

1. Forget while connected: on the second phone, tap the Mac's delete icon,
   then `Forget`.
   - The phone says `Forgot <Mac>. The Mac removed this phone too.`
   - Mac menu > `Paired phones` no longer lists that phone.
2. Forget while the Mac is unreachable: pair the second phone again, turn on
   airplane mode, then forget the Mac on it.
   - The phone says `Forgot <Mac>. The Mac wasn't reachable, so it lists this
     phone until you revoke it there.`
   - The Mac's `Paired phones` still lists it. Revoke it there.
3. Revoke on the Mac: Mac menu > `Paired phones` > `Revoke <first phone>`.
   - The first phone's row reads `Removed by the Mac`, with a red dot and a
     `Pair again` button. It stops trying to connect: the row does not change
     to a retry countdown.
   - That Mac's sessions and notifications disappear from the phone.
4. Tap `Pair again` and pair with a new code.
   - The row is back to `Connected via Wi-Fi · …`.

## 6. Restarting the Mac app with a session open

1. Start agy and trigger a card. Do not answer it.
2. Mac menu > `Quit agy-pocket`.
   - agy keeps running in its terminal and still shows the card.
   - The phone says the Mac is not reachable and keeps retrying.
3. Start the app again: open agy-pocket, or run
   `mac/target/release/agy-pocket app`.
   - Within about 5 seconds the wrapper registers the session again. The
     phone reconnects at its next retry (the countdown on its Macs screen,
     longer the longer the app was down), and the session is back: the same
     session, with the same card open. There is no `New session`
     notification. `Needs input` may alert again for the waiting card.
4. Answer the card on the phone.
   - agy gets the answer.

A wrapper that starts while the app is not running runs agy directly, and
that session never shows up on the phone, even after the app starts. Run
`agy` again once the app runs.

## 7. Emulator: a second test Mac and Tailscale fallback

This runs a second daemon on the same Mac and pretends it is another Mac
whose LAN address does not answer, so the phone has to fall back to
Tailscale. It needs Tailscale on the Mac; the emulator itself does not run
Tailscale. The Mac's Tailscale address is the `100.x.y.z` one (the Tailscale
app shows it).

1. Start the second daemon in a terminal and leave it running:

   ```sh
   dir="$(mktemp -d)"; echo "$dir"   # short path: a Unix socket path must be short
   mac/target/release/agy-pocket daemon --dir "$dir" --port 47348 \
     --name "Test Mac 2" --advertise 10.255.255.1:47348,<tailscale-ip>:47348
   ```

   The steps below call the printed path `<dir>`.

   - It prints its socket, `wss port 47348`, its pin and
     `addrs 10.255.255.1:47348,<tailscale-ip>:47348`.
   - `--name` and `--advertise` are for testing only (`agy-pocket --help`).
2. In another terminal, run `mac/target/release/agy-pocket pair --dir <dir>`
   and paste the `agypocket://` link into `Pairing link` on the emulator.
   - Pairing works even though the first address does not answer.
3. Look at the Macs screen on the emulator.
   - Two Macs: your Mac and `Test Mac 2`.
   - `Test Mac 2` reads `Connected via Tailscale · <tailscale-ip>`. The
     phone tried `10.255.255.1` first and then the Tailscale address 250 ms
     later; the first to answer won.
4. Start a session on Test Mac 2, in a terminal:
   `cd ~/agy-pocket-test && <path to agy-pocket>/mac/target/release/agy-pocket run --socket <dir>/daemon.sock`.
   - The emulator gets `New session` under `Test Mac 2`, separate from your
     Mac's notifications. Sessions open under the right Mac.
5. Stop the second daemon with `Ctrl-C`, then start it again in the same
   terminal with the same `daemon` command.
   - `Test Mac 2` reconnects and the running session comes back.
6. Forget `Test Mac 2` on the emulator, then run
   `mac/target/release/agy-pocket status --dir <dir>`.
   - `devices` is empty.

## Phone asleep

The emulator never really suspends its CPU, so this needs a real phone.

1. Unplug the phone, lock it, and leave it for 15 minutes. Then start an agy
   session on the Mac and trigger a card.
   - Note how long the `Needs input` alert takes to arrive.
2. Lock the phone again and wait another 15 minutes. Quit and restart the Mac
   app while the phone stays locked, then trigger a card in a running
   session.
   - Note how long the phone takes to reconnect and alert.

While a Mac is disconnected and the phone is reconnecting, the app keeps the
phone's CPU awake for at most 60 seconds per outage. After that it waits for
Android's network callbacks and the next connection attempt, which in deep
sleep can come late.

If alerts are late or stop, check the battery settings for agy-pocket:

- Pixel and other phones close to stock Android: Settings > Apps >
  agy-pocket > App battery usage > Unrestricted. The banner on the Macs
  screen asks for the same exemption.
- Samsung: Settings > Battery > Background usage limits > Never sleeping
  apps, then add agy-pocket. On older One UI versions, Battery is under
  Battery and device care.
- Xiaomi and Redmi: on agy-pocket's app info page, turn on Autostart and set
  Battery saver to No restrictions. The menu names vary between MIUI and
  HyperOS versions.
- Other phones: check your phone's battery settings for agy-pocket.

## Network check (optional)

While the app runs and a phone is connected:

```sh
lsof -nP -a -p "$(pgrep -n -f 'agy-pocket( app)?$')" -i
```

The only entries are `TCP *:47347 (LISTEN)` and `ESTABLISHED` connections to
port 47347 from the phones, including from a phone's Tailscale address when
it connects over Tailscale. The one exception is the update check, about 30
seconds after the app starts and then once a day: a short connection to port
443 of `api.github.com` (turn off `Check for updates automatically` to rule it
out). Nothing else connects out.

## Known limits in M2

- A wrapper that started while no daemon was running runs agy directly and
  never attaches later.
- Events from while the daemon was down are not replayed; the session comes
  back with its current state and card.
- The app does not keep a Wi-Fi network without internet connected. If
  Android drops it, the Mac's LAN address is unreachable.
- The four-options-on-a-360x640-dp-screen layout target was checked by
  arithmetic (see `PromptLayout.kt`), not on a device.
- Camera, notifications, the background service, Keystore storage, network
  binding and the wake lock have not been tested on a real device yet. This
  checklist is their first run there.
