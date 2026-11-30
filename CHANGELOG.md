# Changelog

Notable changes to agy-pocket, newest first. Versions follow
[Semantic Versioning](https://semver.org/). The notes of each GitHub release
are the section with its version.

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
