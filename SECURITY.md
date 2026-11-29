# Security

## Reporting a vulnerability

Please report security problems privately, through GitHub's private
vulnerability reporting: open the repository's Security tab and choose
"Report a vulnerability", or go to
<https://github.com/android-imdad/agy-pocket/security/advisories/new>.

Please don't open a public issue for a vulnerability. Include what you found,
the versions of agy-pocket (Mac and Android) and macOS or Android, and the
steps to reproduce it. Fixes go into the latest release only.

## How agy-pocket protects your sessions

agy-pocket lets a phone type into your terminal, so the link between the
phone and the Mac is what has to be protected. The details are in
[protocol/PROTOCOL.md](protocol/PROTOCOL.md).

- The connection is pinned TLS. The Mac app serves phones over TLS 1.3 only,
  with a self-signed certificate it makes once. The phone does not use the
  system's certificate authorities: it connects only if the certificate's
  SHA-256 matches the pin it got from the QR code when it paired.
- Pairing tokens are single use. A pairing code carries 32 random bytes that
  work once and expire after 10 minutes. After 10 failed pairing or reconnect
  attempts from one IP address within 15 minutes, that address is blocked
  for 15 minutes.
- Device secrets are stored hashed. Pairing gives the phone a random secret.
  The Mac stores only its SHA-256 and compares in constant time, and the
  phone keeps the secret encrypted with an Android Keystore key. Revoke a
  phone in the menu (or with `agy-pocket revoke`) and it can no longer
  connect.
- Answers are bound to their card. An answer to a prompt names the card it
  answers, and the Mac types it only while that card is still open and
  unanswered, so a late or replayed answer can't land on a different prompt.
- Everything stays local. The menu-bar app's state (keys, paired phones, the
  socket the wrappers use) lives in `~/Library/Application Support/agy-pocket`,
  readable only by you. Paired phones connect to the Mac, and agy-pocket's
  only outbound connection on the Mac is the daily update check to
  `api.github.com`, which you can turn off. Neither side has telemetry or
  analytics.
