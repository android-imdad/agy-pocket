# Changelog

Notable changes to agy-pocket, newest first. Versions follow
[Semantic Versioning](https://semver.org/). The notes of each GitHub release
are the section with its version.

## 0.3.0-rc.2

Release candidate for 0.3.0, with the changes listed under 0.3.0 in
[CHANGELOG.md](https://github.com/android-imdad/agy-pocket/blob/v0.3.0-rc.2/CHANGELOG.md).

## 0.3.0-rc.1

Release candidate for 0.3.0, with the changes listed under 0.3.0 in
[CHANGELOG.md](https://github.com/android-imdad/agy-pocket/blob/v0.3.0-rc.1/CHANGELOG.md).

## 0.3.0

agy's panels show up on the phone, and the reply box lists agy's slash
commands.

### Mac

- Slash commands such as `/usage`, `/model` and `/artifact` open a panel
  under agy's input box that takes every key until Esc. Text sent from the
  phone while one was open never reached agy, and later messages seemed to
  vanish until someone pressed Esc at the Mac. Now the Mac presses Esc
  first, waits for agy's input box, then types the text. If the panel stays
  open, nothing is typed and the phone gets an error.
- The Mac recognises a panel from the screen and sends its title, rows and
  key hint to the phone while it is open, in a new `panel` message
  ([PROTOCOL.md](https://github.com/android-imdad/agy-pocket/blob/v0.3.0/protocol/PROTOCOL.md#panels-mac-to-phone-not-queued)).
  The session's state is `unknown` meanwhile. New `page-up` and `page-down`
  keys scroll a panel that pages.
- The panel message also lists the panel's own keys from its key hint row
  (`y` Approve, `n` Reject in the `/artifact` review) and agy's name for
  Esc. A phone presses one with the new `panel_action` input. The Mac types
  the key only while that panel is still on screen, and answers
  `panel_stale` otherwise. Arrows, page keys, `ctrl+` keys and keys it
  doesn't recognise are left out.
- The `welcome` lists the 50 slash commands agy 1.5.20 ships with, for the
  phone's `/` list. It never includes your own skills or commands.
- The chat no longer picks up agy's header, account e-mail included, when
  agy draws the logo beside it. It also skips frames while a panel or the
  `/` menu is open: a tall one pushes the input box to the top of the screen,
  and the few rows left above it used to turn into stray messages and gaps.
- A test build (a version with a suffix such as `-rc.1`) now hears about
  newer test builds. Its update check asks GitHub for the ten most recent
  releases, prereleases included, and picks the highest version. A full
  release still asks for the latest release only.

### Android

- An open panel shows as a card at the end of the chat: its title, its rows
  in monospace, agy's key hint and a Close button. Quota bars are drawn to
  fit the phone with their numbers beside them. A panel that pages gets Page
  up and Page down. The top bar says "Panel open", and a note above the
  reply box says that Send closes the panel first.
- The panel's own keys are buttons on the card, so a plan review can be
  approved or rejected from the phone: Approve, Reject, Approve all and
  Preview, then Done. The `/model` picker gets Select.
- Typing `/` in the reply box lists agy's commands with their descriptions,
  narrowed as you type. A tap puts the command in the box, and Send runs it.
  The terminal view's text row has the same list.
- A test build of the app now hears about newer test builds too, the same
  way as the Mac: it asks for the ten most recent releases and picks the
  highest version.
- The answer to "Check for updates now" stays on screen until you dismiss
  it. It names this phone's version and the latest release's when they
  differ, and a newer release gets a View release button that opens its
  page.

### Compatibility

- A 0.2.0 phone keeps working with this Mac. It shows no panel card or `/`
  list, and the Mac still closes a panel before it types that phone's text.
  So a `y` sent from a 0.2.0 phone no longer reaches a plan review; approve
  it from an updated phone or at the Mac.
- This phone keeps working with a 0.2.0 Mac, which sends no panels and no
  commands. The phone then shows neither, as before.
- The protocol is still version 1. Panels and commands are additions listed
  in the `welcome`'s `features`.

## 0.2.0

The phone shows an agy session as a chat, with the terminal mirror one tap
away.

### Mac

- The wrapper rebuilds agy's conversation from the screen it already
  mirrors: your prompts, agy's replies with their bold text, inline code,
  lists and code blocks, the tool calls and how they ended, and short
  notices. It reads nothing else, neither agy's files nor its logs.
  [docs/chat.md](https://github.com/android-imdad/agy-pocket/blob/v0.2.0/docs/chat.md)
  explains how, and where it falls short.
- The chat stays in memory, in the wrapper and the menu-bar app, while the
  session runs. It is never written to disk and goes when the session ends.
  A session keeps at most 5000 messages and 2 MiB of text; the oldest go
  first.
- The daemon lists `chat` in the `features` of its `welcome`. A phone asks
  for a session's chat with `"chat": true` on `subscribe`, and then gets
  `chat_snapshot`, `chat_append` and `chat_update` messages
  ([PROTOCOL.md](https://github.com/android-imdad/agy-pocket/blob/v0.2.0/protocol/PROTOCOL.md#chat-view-mac-to-phone-not-queued)).
  A phone that doesn't ask gets screens only, as before.
- The question tool's row is `waiting` while its card is open and `done`
  once the card is gone, so the phone shows the right dot.
- The tests check every frame of the agy recordings they replay, as well as
  the raw bytes, for user names and e-mail addresses.

### Android

- The session screen opens on a chat. Your prompts sit on the right, and
  agy's replies show as formatted text you can select and copy. Tool calls
  are compact cards with the tool's name, arguments and status; tap one to
  see its output. agy's open prompt card is the newest message, with its
  buttons and write-in field.
- While you're at the bottom, the chat follows new messages and replies as
  they stream in. Scroll up and it stays put, with a round button that
  jumps to the latest message.
- The reply box grows to six lines, and its keyboard button opens the keys
  bar. While agy works and the box is empty, Send turns into Stop, which
  sends Esc.
- The Chat and Terminal switch in the top bar brings up the terminal mirror,
  laid out as in 0.1.0.
- The chat holds the session's whole history, as far as the Mac keeps it.
  On the phone it stays in memory too: it is never stored, logged or put in
  a notification, and it goes when the session ends. A session screen that
  is still open keeps showing it until you leave.
- When the menu-bar app on the Mac restarts, an open session picks up again
  once its wrapper reconnects, without an "unknown session" error.

### Compatibility

- A 0.1.0 phone keeps working with a 0.2.0 Mac and shows the terminal mirror
  as before.
- A 0.2.0 phone keeps working with a 0.1.0 Mac. It shows the terminal
  mirror, without the switch, and a note suggesting you update agy-pocket on
  that Mac.
- The protocol is still version 1. The chat messages are additions that a
  phone asks for.

## 0.1.0

The first release: a Mac menu-bar app and an Android app that let you answer
the prompts of the `agy` CLI (Google Antigravity) from your phone.

### Mac

- `agy-pocket run` starts the unmodified agy in a pseudo-terminal and mirrors
  it to your terminal byte for byte. It reads agy's screen to find prompt
  cards (commands, questions, trust) and the end of each turn. If the menu-bar
  app is not running, it runs agy directly.
- agy gets exactly the arguments, working directory and environment it would
  get without agy-pocket. That now includes `DYLD_*` variables and
  `__CF_USER_TEXT_ENCODING`, which macOS removed or set in agy-pocket's own
  environment before it could pass them on.
- `agy-pocket.app` is a menu-bar app (no Dock icon). It runs a daemon that
  serves paired phones over a TLS 1.3 WebSocket on port 47347, on your local
  network or over Tailscale, and shows a QR code for pairing.
- The menu installs and removes a shell function in `~/.zshrc` that sends
  `agy` through `agy-pocket run`, and falls back to the real agy if the app
  is gone.
- Open at login (macOS 13 and later), off by default.
- A daily check for a newer release on GitHub, which you can turn off. The
  app never downloads or installs anything itself.
- Sessions survive a restart of the menu-bar app: the wrapper reconnects and
  registers the same session again.
- Several phones can be paired. An answer is tied to the card it answers, so
  a late answer from a second phone, or after you answered at the keyboard,
  types nothing.
- The command line has `daemon`, `pair`, `status`, `revoke`, `install-shell`
  and `remove-shell` for use without the menu bar.

### Android

- Pair by scanning the QR code or pasting the pairing link. The app pins the
  Mac's certificate and keeps its device secret encrypted with an Android
  Keystore key.
- A foreground service keeps a connection to every paired Mac and posts one
  notification per session: New session, Needs input (with the prompt on the
  lock screen) and Finished.
- The session screen shows the prompt card with a button per option, a
  write-in field, a live mirror of the terminal, a keys bar and a text box.
- Prompt buttons shorten the quoted command instead of cutting off the end of
  a label, so "(Persist to settings.json)" always shows.
- It reaches a Mac on the local network or over Tailscale, tries all known
  addresses at once, and follows network changes.
- Forget a Mac on the phone, and the Mac removes the phone too when it can be
  reached. A phone revoked on the Mac says so and stops connecting.
- A daily check for a newer release on GitHub with a quiet notification and a
  banner that open the release page. Turn it off in the Macs screen's menu.
- Android 10 or later. No Firebase, Google Play services or analytics.

### Releases

- The Mac app is a universal (Apple silicon and Intel) `agy-pocket.app` in a
  DMG, signed with a Developer ID certificate, notarized and stapled.
- The Android app is a signed, R8-minified APK.
- Each release has the DMG, the APK and `SHA256SUMS.txt`, built and signed in
  GitHub Actions.

## 0.1.0-rc.1

Release candidate for 0.1.0, with the changes listed under 0.1.0 in
[CHANGELOG.md](https://github.com/android-imdad/agy-pocket/blob/v0.1.0-rc.1/CHANGELOG.md).
