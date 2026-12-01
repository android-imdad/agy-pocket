# agy-pocket protocol, version 1

Two links:

1. **Phone link**: the Android app talks to the Mac daemon (`agy-pocket app`)
   over a TLS 1.3 WebSocket, on the LAN or over Tailscale.
2. **Local link**: each wrapper (`agy-pocket run`) and the CLI talk to the
   daemon over a Unix socket.

All messages are JSON objects with a `type` field. Field names are
`snake_case`. Times are Unix epoch milliseconds (integers). Receivers ignore
unknown fields. The phone ignores unknown `type`s. The daemon answers an
unknown `type` with `error` (`bad_request`).

## 1. Phone link

### Transport

- `wss://<ip>:<port>/v1`. The default port is 47347 (config file
  `config.json`, key `port`).
- TLS 1.3 only. The server certificate is a self-signed ECDSA P-256
  certificate made once with rcgen and kept in the daemon's state directory.
- The phone does not use the system trust store. It accepts the connection
  only if `base64url_nopad(SHA-256(leaf certificate DER))` equals the `fp`
  from pairing. Hostname verification passes only when that pin matched.
- One JSON message per WebSocket text frame. The daemon closes a connection
  that sends a frame over 1 MiB. The phone may drop such a frame and carry on.
- The daemon sends a WebSocket ping every 20 s. The phone may ping too.
- A connection must send `pair` or `hello` as its first message within 10 s,
  or the daemon closes it.

### Pairing URI (QR code)

```
agypocket://pair?v=1&name=<mac name>&addrs=<ip:port>,<ip:port>&fp=<pin>&t=<token>
```

| Param | Meaning |
| --- | --- |
| `v` | protocol version, `1` |
| `name` | the Mac's display name, percent-encoded UTF-8 (a space is `%20`; the daemon never writes `+`) |
| `addrs` | comma-separated `ipv4:port` candidates, in the order of [Addresses](#addresses) |
| `fp` | certificate pin: base64url, no padding, of SHA-256 over the cert DER (43 chars) |
| `t` | pairing token: 32 random bytes, base64url, no padding (43 chars). Single use, valid 10 minutes |

Example:

```
agypocket://pair?v=1&name=Studio%20Mac&addrs=192.168.1.20:47347,10.0.0.5:47347&fp=q3uS0n2x8P0r5s2u9DkqQ6m3W1yQxQv1kR0bZ8eYJ0A&t=Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg
```

The phone tries the addresses as described in
[Reaching the Mac](#reaching-the-mac) and keeps the first one that connects
and matches the pin.

### Addresses

The daemon advertises the IPv4 addresses of its interfaces that are up, not
loopback and not link-local (169.254.0.0/16), in this order:

1. RFC 1918 LAN addresses (10/8, 172.16/12, 192.168/16), `en0` first;
2. Tailscale addresses (100.64.0.0/10);
3. anything else.

Tailscale is recognised only by that address range. The daemon never asks
Tailscale (no CLI, no local API) and does no discovery. When the daemon binds
one address (`bind` in `config.json`), that address is the only one. For
tests, `agy-pocket daemon --advertise IP:PORT,...` replaces the list and
`--name NAME` replaces the Mac name; see `agy-pocket --help`.

The same list goes into every pairing link and every `welcome` (`addrs`), so
a phone learns new addresses each time it connects, for example after the
Mac's DHCP lease changed. The phone merges them into what it stored: the
`welcome` list first, in the daemon's order, then the address that last
worked if the list lacks it, then the older stored addresses, without
duplicates, at most 8.

### Reaching the Mac

The phone tries every stored address of a Mac at once, Happy Eyeballs style.
It starts the address that last worked, then the others in stored order,
each about 250 ms after the one before (or at once when every attempt so far
has failed). Each attempt has about 4 s to connect, finish TLS and open the
WebSocket. The first attempt that finishes TLS with the matching pin and gets
a `welcome` to its `hello` wins; the phone cancels the others. The pin check
makes any address safe to try. An `auth_failed`, `revoked` or `version`
error on any attempt stops all of them (see [Failures](#authentication)). The
phone races again on every reconnect and when its networks change.

Android sends traffic over its default network, which may be mobile data
when the Wi-Fi has no internet access. So the phone opens sockets for
RFC 1918 and link-local addresses on a Wi-Fi or Ethernet network (preferring
one whose subnet holds the address), even when Android has not validated it.
For Tailscale and other addresses it uses the default network, which is
Tailscale's VPN while Tailscale is on.

### Authentication

**First pairing.** The phone connects to an address from the URI and sends:

```json
{"type":"pair","v":1,"token":"Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg","device_name":"Pixel 8"}
```

On success the daemon marks the token used, creates a device and replies:

```json
{"type":"paired","device_id":"d_3Jk9Qm2LxV8aPz1R","device_secret":"Q2hhbmdlIG1lIHRvIGEgcmVhbCAzMi1ieXRlIHNlY3JldCE","mac_id":"m_7Hc2Wq9ZsK4bNy0T","mac_name":"Studio Mac"}
```

followed by a `welcome`. The connection is then authenticated, just like one
opened with `hello`: the phone may keep using it, or close it and reconnect
with `hello`. The daemon
stores only SHA-256 of `device_secret`. The phone stores the secret encrypted
with an Android Keystore key.

**Reconnect.** Every later connection starts with:

```json
{"type":"hello","v":1,"device_id":"d_3Jk9Qm2LxV8aPz1R","secret":"Q2hhbmdlIG1lIHRvIGEgcmVhbCAzMi1ieXRlIHNlY3JldCE","epoch":"e_Lw0q8Rk2","ack":41}
```

`epoch` and `ack` are optional: the `epoch` from the last `welcome` the phone
saw, and the highest event `seq` it has processed in that epoch. The daemon
replies with `welcome`, then replays every event still queued for this
device, oldest first. It first drops queued events with `seq <= ack`, but
only when `epoch` matches its current epoch (after a daemon restart the queue
starts empty and old `seq` values mean nothing).

**Failures.** If `pair` or `hello` fails, the daemon sends `error` and
closes the connection. Codes:
`bad_token` (unknown token), `token_used`, `token_expired`, `auth_failed`
(unknown device or wrong secret), `revoked` (sent to a connected device when
the user revokes it), `rate_limited`, `version`, `not_authenticated`,
`bad_request`. After 10 failed `pair` or `hello` attempts from one IP address
within 15 minutes, that address is blocked for 15 minutes (`rate_limited`).

`revoked` and `auth_failed` mean the Mac no longer knows this phone. The phone
marks that Mac "Removed by the Mac", stops reconnecting to it (no backoff
loop) and offers to pair again. `version` stops reconnecting too.

```json
{"type":"error","code":"token_used","message":"this pairing code was already used"}
```

### Welcome

```json
{
  "type": "welcome",
  "v": 1,
  "mac_id": "m_7Hc2Wq9ZsK4bNy0T",
  "mac_name": "Studio Mac",
  "addrs": ["192.168.1.20:47347", "100.101.102.103:47347"],
  "epoch": "e_Lw0q8Rk2",
  "last_seq": 57,
  "features": ["chat", "panel", "commands"],
  "commands": [
    {"name": "add-dir", "description": "Add a directory to the workspace"},
    {"name": "clear", "aliases": ["new"], "description": "Clear conversation and start a new one"},
    {"name": "usage", "aliases": ["quota"], "description": "View model quota usage"}
  ],
  "sessions": [
    {
      "id": "4f1c2b9a7e6d5c4b3a291807f6e5d4c3",
      "cwd": "/Users/me/src/shop",
      "project": "shop",
      "started_at": 1795955930322,
      "state": "card",
      "card": {"id": "c3", "kind": "command", "title": "Command", "question": "Run this command?",
               "summary": "echo hello",
               "detail": ["Requesting permission for:", "echo hello"],
               "options": [{"index": 1, "label": "Yes, run command", "highlighted": true, "write_in": false},
                           {"index": 4, "label": "No, cancel", "highlighted": false, "write_in": false}],
               "write_in": false, "answer_open": false, "answer_text": null}
    }
  ]
}
```

`epoch` changes every time the daemon starts. When it changes, the phone
resets its `ack` to 0 and discards its cached session list. `last_seq` is the
newest `seq` the daemon has assigned. `sessions` holds only sessions that are
still running, each with its current `state` and open `card` (or `null`).
`addrs` is the daemon's current address list ([Addresses](#addresses)); a
daemon from before M2 leaves it out. `features` lists the optional parts of
the protocol the daemon speaks:

| Feature | Meaning |
| --- | --- |
| `chat` | the [chat view](#chat-view-mac-to-phone-not-queued) |
| `panel` | [panels](#panels-mac-to-phone-not-queued), and the `page-up` and `page-down` keys |
| `commands` | `commands` in the `welcome` |

A daemon from before M4 leaves `features` out, and one from before M5 lists
`chat` only. A phone uses a feature only when the daemon lists it.

`commands` holds agy's built-in slash commands, in agy's order, for a list
the phone offers when the user types `/`. `name` is the command without its
slash, `aliases` the other names agy accepts for it (left out when there
are none), and `description` agy's one-line description. The list is the
one agy 1.5.20 ships, read off agy's `/` menu once and kept in the Mac
helper, so a newer helper can bring a newer list. It never holds the user's
own skills and commands, which agy lists in the same menu. A daemon without
the `commands` feature leaves it out.

A command goes to agy as ordinary `text`. agy's own completion writes
`/usage ` with a trailing space, and Enter then runs the command, so a
phone that offers the list sends the command that way. Without the space,
a full name plus Enter ran too in the recordings (`/artifact`), but a
partial name (`/usa`) plus Enter only completes it in agy's input box, as
it does at the keyboard.

### Events (Mac to phone, queued)

The daemon writes the `welcome`, then the whole replay in `seq` order, before
any live event. `last_seq` in the `welcome` counts all events of the epoch
(one counter for all devices), so every replayed event has `seq <= last_seq`
and every later event is live. The replay can be older than the `welcome`
snapshot. Applied in order on top of it, it ends in the snapshot's state,
because every change in the snapshot was also an event. The phone may also
skip replayed events whose effect the snapshot already shows.

Every event carries `seq`, a per-epoch counter that starts at 1 and only goes
up. The daemon keeps a bounded queue (1000 events) per paired device of events
that device has not acknowledged. It keeps the queue while the device is
offline and replays it on the next `hello`. When the queue is full, the
oldest event is dropped. The phone sends `ack` after it has handled events,
and drops any event whose `seq` it has already seen in this epoch.

```json
{"type":"ack","seq":57}
```

**session_started**: a wrapper started agy.

```json
{"type":"session_started","seq":51,"session":{"id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","cwd":"/Users/me/src/shop","project":"shop","started_at":1795955930322,"state":"starting","card":null}}
```

With `"resumed": true`, a session that was already running registered again
after the daemon restarted (see [Wrapper session](#wrapper-session)): same
`id` and `started_at`, with its current `state` and `card`. The phone shows
it again without a "new session" alert.

```json
{"type":"session_started","seq":3,"resumed":true,"session":{"id":"9a8b7c6d5e4f30211f2e3d4c5b6a7980","cwd":"/Volumes/work/blog","project":"blog","started_at":1795955930322,"state":"card","card":{"id":"c3","kind":"command","title":"Command","question":"Run this command?","summary":"echo hello","detail":["Requesting permission for:","echo hello"],"options":[{"index":1,"label":"Yes, run command","highlighted":true,"write_in":false},{"index":4,"label":"No, cancel","highlighted":false,"write_in":false}],"write_in":false,"answer_open":false,"answer_text":null}}}
```

**state**: the session's screen state changed.

```json
{"type":"state","seq":52,"session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","state":"working"}
```

| `state` | Meaning |
| --- | --- |
| `starting` | agy has not drawn its main screen yet |
| `idle` | input box with `? for shortcuts`: waiting for a new prompt |
| `working` | the agent is running (spinner, `esc to cancel`) |
| `card` | a prompt card is open (see `card`) |
| `interrupted` | idle after the user pressed Esc during a turn |
| `exit_pending` | `press ctrl+c again to exit` |
| `unknown` | none of the above: for example the slash-command menu, or a [panel](#panels-mac-to-phone-not-queued) that holds the keyboard |

**card**: a prompt card opened, or the open card changed (highlight moved,
write-in box opened, text typed). A changed card keeps its `id`.

```json
{
  "type": "card", "seq": 53, "session_id": "4f1c2b9a7e6d5c4b3a291807f6e5d4c3",
  "card": {
    "id": "c4",
    "kind": "question",
    "title": "Question",
    "question": "Question 1/1: Which colour do you prefer?",
    "summary": "Question 1/1: Which colour do you prefer?",
    "detail": [],
    "options": [
      {"index": 1, "label": "(Recommended) Blue", "highlighted": true, "write_in": false},
      {"index": 2, "label": "Green", "highlighted": false, "write_in": false},
      {"index": 3, "label": "Red", "highlighted": false, "write_in": false},
      {"index": 4, "label": "Yellow", "highlighted": false, "write_in": false},
      {"index": 5, "label": "Write-in...", "highlighted": false, "write_in": true}
    ],
    "write_in": true,
    "answer_open": false,
    "answer_text": null
  }
}
```

| Field | Meaning |
| --- | --- |
| `kind` | `command` (Run this command?), `file` (create, edit or delete file), `question` (question tool), `trust` (workspace trust dialog), `approval` (any other numbered approval), `unknown` (agy rang for input but the card could not be parsed; `detail` then holds the bottom screen rows) |
| `title` | the card title row (`Command`, `Create file`, `Question`, ...) |
| `question` | the line above the options, with rows agy wrapped joined by one space |
| `summary` | the one line that says what the card is about: the command (`command`), the file path (`file`; when agy cut the path off at the right edge, the path from the tool line above the title, with its middle elided), the folder (`trust`), otherwise the question. `null` for `unknown`. Phones use it as the headline |
| `detail` | rows between the title rule and the question: command text, file path, diff rows. A wrapped command or path is joined into one entry |
| `options[].index` | the number agy shows (1-based). Trust options are not numbered on screen. They get their 1-based position |
| `options[].label` | the option text; a label agy wrapped onto more rows is joined with one space |
| `options[].highlighted` | the row with agy's `>` marker |
| `options[].write_in` | this option opens a free-text box |
| `write_in` | the card has a write-in option |
| `answer_open`, `answer_text` | the write-in box is open, and its current text |

**card_resolved**: the open card closed, whoever answered it (the phone, or
the keyboard at the Mac).

```json
{"type":"card_resolved","seq":54,"session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","card_id":"c4"}
```

**finished**: a turn ended. agy rang `ready for input`, or the screen went
from working to idle without a bell. Denying a tool with its `No, ...` option
also ends the turn (agy shows `User declined the tool call` and
`Interrupted`), and agy rings `ready for input` for it, so it counts as
finished. Esc interrupts without a bell and does not.

```json
{"type":"finished","seq":55,"session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}
```

**session_ended**: agy exited, or the wrapper disconnected. `exit_code` is
`null` when unknown.

```json
{"type":"session_ended","seq":56,"session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","exit_code":0}
```

### Screen mirror (Mac to phone, not queued)

The phone subscribes to the sessions it is showing:

```json
{"type":"subscribe","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}
{"type":"subscribe","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","chat":true}
{"type":"unsubscribe","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}
```

`"chat": true` also asks for the [chat view](#chat-view-mac-to-phone-not-queued).

On `subscribe` the daemon sends the latest `screen` at once, then a new one
whenever the screen changes, at most 8 per second per session. Screens have no
`seq` and are never queued or replayed.

```json
{
  "type": "screen",
  "session_id": "4f1c2b9a7e6d5c4b3a291807f6e5d4c3",
  "cols": 120, "rows": 40,
  "cursor": {"row": 37, "col": 2, "visible": true},
  "alt_screen": true,
  "lines": [
    [{"t": "● ", "fg": "#cdcd00"}, {"t": "Bash", "fg": "#cdcd00", "b": true}, {"t": "(echo hello)", "fg": "#e5e5e5"}],
    [],
    [{"t": "> 1. Yes, run command", "fg": "#5c5cff"}]
  ]
}
```

`lines` has exactly `rows` entries. Each line is a list of runs. Joined, a
line's `t` values give the row text with trailing spaces trimmed. Wide
characters appear once, and each takes two columns. Run fields:

| Field | Meaning |
| --- | --- |
| `t` | text |
| `fg`, `bg` | `#rrggbb`. Omitted means the terminal default foreground or background |
| `b`, `d`, `i`, `u`, `inv` | bold, dim, italic, underline, inverse. Omitted means false |

### Chat view (Mac to phone, not queued)

The Mac also keeps each session's conversation as a list of messages for a
chat view: the user's prompts, agy's replies, tool rows and short notices.
It rebuilds them from the screen it already mirrors and reads nothing else
([docs/chat.md](../docs/chat.md) explains how, and where it falls short).
The chat is kept in memory while the session runs and is dropped when the
session ends.

A phone asks for it per session, with `"chat": true` on `subscribe` (see
[Screen mirror](#screen-mirror-mac-to-phone-not-queued)). A daemon that has
the chat view lists `chat` in `features` in its `welcome`. A daemon from
before M4 ignores the field and sends screens only, so the phone keeps its
screen mirror. A `subscribe` without `chat` gets no chat messages.

On a `subscribe` with `chat`, the daemon sends the latest `screen`, the
`panel` (from a daemon with [panels](#panels-mac-to-phone-not-queued)), then
the whole chat as `chat_snapshot`, then each change as `chat_append` or
`chat_update`. Like screens, chat messages have no `seq` and are never queued
or replayed. After a reconnect, the phone subscribes again and gets a new
snapshot. Another `subscribe` on the same connection also sends a new
snapshot, and `unsubscribe` stops screens and chat together.

**chat_snapshot**: the whole chat, oldest first.

```json
{
  "type": "chat_snapshot", "session_id": "4f1c2b9a7e6d5c4b3a291807f6e5d4c3",
  "part": 0, "more": false, "trimmed": false,
  "messages": [
    {"id": 1, "kind": "user", "text": "Run `ls -la` in the terminal and tell me how many entries it lists."},
    {"id": 2, "kind": "tool", "name": "Bash", "args": "ls -la", "status": "done", "output": []},
    {"id": 3, "kind": "agent", "text": "`ls -la` lists **4 entries**:\n\n- `.` (current directory)\n- `..` (parent directory)\n- notes.txt\n- src"}
  ]
}
```

A snapshot with more than 256 KiB of text, or more than 1000 messages, comes
in parts. `part` counts from 0, and `more` is true on every part but the
last. Part 0 replaces the phone's chat; later parts add to it. A part holds
at least one message (an empty chat is one part with none). `trimmed` is true
when the Mac has dropped older messages to stay within its limits, so the
phone can say that earlier history is missing.

A `chat_snapshot` can also arrive without a new `subscribe`: when the wrapper
registers the session again (after the menu-bar app restarted, or the
wrapper's connection broke). It replaces the chat in the same way.

**chat_append**: new messages at the end, oldest first.

```json
{"type":"chat_append","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","messages":[{"id":4,"kind":"user","text":"Thanks, now delete notes.txt"},{"id":5,"kind":"tool","name":"Bash","args":"rm notes.txt","status":"waiting","output":[]}]}
```

**chat_update**: a message changed. It replaces the message with the same
`id`: a reply that grows while agy streams it, a tool row that went from
`running` to `done`. The phone ignores an update for an `id` it does not
have.

```json
{"type":"chat_update","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","message":{"id":5,"kind":"tool","name":"Bash","args":"rm notes.txt","status":"done","output":[]}}
```

More message shapes:

```json
{"id":6,"kind":"notice","text":"Interrupted · What should Antigravity CLI do instead?"}
{"id":7,"kind":"gap"}
{"id":8,"kind":"divider"}
{"id":9,"kind":"agent","text":"…the end of a very long reply","trimmed":true}
```

| Field | Meaning |
| --- | --- |
| `id` | unique in the session, and increasing: messages are in `id` order |
| `kind` | what the message is (table below). The phone skips a kind it does not know |
| `text` | `user` and `notice`: plain text. `agent`: the Markdown subset below. Lines are separated by `\n` |
| `name`, `args` | `tool`: the tool row `● Name(args)`. `args` keeps the `...` where agy shortened a long argument |
| `status` | `tool`: `running` (agy draws `○`), `waiting` (a yellow `●`: an open card asks about this tool), `done` (a green `●`), `cancelled` (a grey `●`: declined or interrupted), `failed` (a red `●`; none seen in agy 1.5.20 yet). The question tool's `? ...` row has no dot: it is `waiting` while its card is open, and `done` once the card is gone. The phone treats a value it does not know as `done` |
| `output` | `tool`: the rows agy drew under the tool row. Empty while agy shows the output collapsed (`ctrl+o to expand`), which is how agy draws it unless someone expands it at the Mac. The Mac never expands it |
| `trimmed` | `true` when the Mac dropped the start of this message to keep it under 256 KiB. Omitted otherwise |

| `kind` | What it is |
| --- | --- |
| `user` | a prompt the user sent, a slash command (`/artifact`), or the answer to a question card (`Teal`) |
| `agent` | agy's reply |
| `tool` | a tool call. agy's question tool shows as `name` `Question`, with the question in `args` |
| `notice` | a `⎿` result line (`Review submitted`, `Interrupted · ...`), agy's own line in a prompt row (`[Rejected] implementation_plan.md`), or another short status line |
| `gap` | rows went past that the Mac did not see. The phone shows "Some lines weren't shown on screen" |
| `divider` | the conversation was cleared (`/clear`); a new one starts below it. The phone shows a separator |

The open card stays out of the chat: the phone shows it from `card` and
`card_resolved`, as the newest bubble.

**Markdown in `agent` text.** The Mac writes this subset and nothing else:

- Paragraphs, separated by a blank line. A single `\n` inside a paragraph or
  a list item is a line break that agy drew, so the phone starts a new line
  there (it does not turn it into a space). The Mac has already joined the
  rows agy wrapped.
- Lists: `- ` items and `1. ` items, one per line. A nested item, and an
  extra line of an item, are indented by the width of the item's marker
  (2 spaces for `- `).
- Code blocks, fenced by three or more backticks, with no language.
- `**bold**` and `` `code` `` spans. A code span uses more backticks when its
  text holds backticks.
- Elsewhere, a backslash before ASCII punctuation stands for that character
  (CommonMark escapes). The Mac escapes `` \ ` * _ [ ] < > & ~ | `` in text,
  and `#`, `-`, `+`, `=` and `1.` at the start of a line.

There are no headings, links, images, tables or HTML. A CommonMark renderer
with hard line breaks shows the subset as intended.

**Limits.** Per session, the Mac keeps at most 5000 messages and 2 MiB of
text, and drops the oldest first. One message holds at most 256 KiB of
text: a longer reply loses its start and gets `trimmed`. Snapshot parts
carry at most 256 KiB of text each, so every chat message stays well under
the 1 MiB frame limit. The phone may keep messages a later snapshot no
longer has; that snapshot still replaces them.

### Panels (Mac to phone, not queued)

Some of agy's slash commands open a panel under the input box that takes
every key until Esc closes it: `/usage` (a long text that scrolls), the
`/model` picker, the `/artifact` review. While one is open, agy drops typed
text or reads it as the panel's own keys (`y` and `n` decide in the
review), so text from the phone would not reach agy's input box.

The Mac recognises a panel by its last rows: a key hint row that names
`esc` with a capitalised verb (`esc Close`, `esc Go Back`, `esc Done`), with
nothing under it but agy's right-aligned status line. A prompt card, the
`/` menu and the idle screen end in agy's own footer (`esc to cancel`,
`? for shortcuts`) instead. While a panel is open the session's `state` is
`unknown`.

A daemon that has panels lists `panel` in `features`. It sends `panel` to
every phone subscribed to the session, with or without the chat: when a
panel opens, when what it shows changes (it scrolled, the highlight
moved), and with `panel` null when it closes. On `subscribe` it sends the
current one after the `screen`, or `panel` null when none is open. Like
screens, panels have no `seq` and are never queued or replayed.

```json
{"type":"panel","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","panel":{"id":"p1","title":"Models & Quota","rows":["  Account: someone@example.com","","  Weekly Limit Remaining","    [██████████░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░] 20.00%","    Refreshes in 2d 4h"],"hint":"↑/↓ Scroll · pgup/pgdown Page · ctrl+end Bottom · ctrl+home Top · esc Close","scroll":{"first":1,"last":27,"total":30},"close_label":"Close"}}
{"type":"panel","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","panel":{"id":"p2","title":"Action required (1 left)","rows":["› □ new implementation_plan.md   open  approve reject"],"hint":"Keyboard: ↑/↓ Navigate  y/n Approve/reject  shift+a Approve all  p Preview  ctrl+g open in editor  esc Done","actions":[{"id":"y","label":"Approve"},{"id":"n","label":"Reject"},{"id":"shift+a","label":"Approve all"},{"id":"p","label":"Preview"}],"close_label":"Done"}}
{"type":"panel","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","panel":null}
```

| Field | Meaning |
| --- | --- |
| `id` | names the panel in a `panel_action`. A new id whenever the hint row changes (another panel, or other keys); the same while the panel only scrolls or moves its highlight |
| `title` | the panel's first row (`Models & Quota`, `Switch Model`, `Action required (1 left)`), without agy's `└ ` mark. Empty when that row is indented, so it is not a title |
| `rows` | the rows under the title as agy drew them, as plain text: trailing spaces trimmed, blank rows kept between rows, at most the terminal's width. Bars are block characters (`█`, `░`) |
| `hint` | agy's key hint row |
| `scroll` | `first`, `last`, `total`: the panel shows lines `first` to `last` of `total` (agy's `(1–27 of 30 lines)` row, which is left out of `rows`). Left out when the panel does not scroll |
| `actions` | the panel's own keys from the hint row, in agy's order: `id` is agy's name for the key, `label` what the hint row says it does (below). Left out when there are none |
| `close_label` | what the hint row calls Esc (`Close`, `Done`, `Go Back`) |

**Actions.** The hint row is a list of groups, `keys label`, apart by
` · ` or two spaces. A group is an action when its key is a lowercase
letter (`p Preview`), `shift+` and a lowercase letter
(`shift+a Approve all`), or `enter` (`enter Select`). Paired keys take
paired labels: `y/n Approve/reject` is `y` "Approve" and `n` "Reject". Each
label starts with a capital letter, the rest as agy wrote it. Left out: keys that move
around (arrows, `pgup/pgdown`, `ctrl+home`, `tab`, and labels such as
`Scroll`, `Navigate`, `Page`), other `ctrl+` keys (`ctrl+g open in editor`
opens an editor on the Mac), `esc` (it gives `close_label`), and any key or
pairing the Mac does not know.

The phone shows the panel and closes it with an Esc `key`. Keys go to the
panel as typed: arrows move in it, and `page-up` and `page-down` scroll a
panel whose hint says `pgup/pgdown`. A phone presses one of the panel's
actions with a `panel_action` input:

```json
{"type":"input","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","input":{"kind":"panel_action","action":"y","panel_id":"p2"}}
```

It names an action the panel lists, never a key of its own choosing. The
daemon refuses it when the session's open panel has another `id`, or none;
the wrapper waits for a fresh look at the screen and presses the key only
while that panel's hint row is still there, and refuses an action the panel
does not list. A refused action types nothing, and the sender gets `error`
with code `panel_stale`. The wrapper types a letter as itself, `shift+` and
a letter as the capital letter, and `enter` as Enter. Under the kitty
keyboard flags agy turns on (1 and 4), a letter typed with no modifier but
Shift is still sent as its text.

```json
{"type":"error","code":"panel_stale","message":"this panel is no longer open on the Mac","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}
```

A phone sends `page-up`, `page-down` and `panel_action` only to a daemon
that lists `panel`.

Free text (`text` with no card open) never goes into a panel. The wrapper
waits for a fresh look at the screen first: when a panel holds the
keyboard, it presses Esc and waits for agy's input box to come back, for at
most 2 s, then types the text and Enter as usual. When the panel does not
close in time, nothing is typed and the sender gets `error` with code
`panel_open`. When a card opened before the text's turn came, nothing is
typed either, and the sender gets `card_required`.

```json
{"type":"error","code":"panel_open","message":"an agy panel stayed open, so nothing was typed","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}
```

### Input (phone to Mac)

```json
{"type":"input","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","input":{"kind":"option","index":4,"card_id":"c3"}}
{"type":"input","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","input":{"kind":"text","text":"Teal","submit":true,"card_id":"c4"}}
{"type":"input","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","input":{"kind":"text","text":"Explain the diff","submit":true}}
{"type":"input","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","input":{"kind":"key","key":"shift-tab"}}
```

| `input.kind` | Fields | What the wrapper types |
| --- | --- | --- |
| `option` | `index`, `card_id` (required) | the option's digit (agy confirms at once, no Enter). For a card without numbers (trust), or an index above 9, it moves the highlight with Up/Down and presses Enter. The deny path is the `No, ...` option's digit, never Esc. Both end the turn, but only the digit records a denial and gets agy's `ready for input` bell |
| `text` | `text`, `submit`; `card_id` (required) when it answers a card's write-in box | If the open card has a write-in option, it first opens the write-in box (that option's digit) and waits for it. Then it types `text`, then Enter if `submit` is true. With no card open, the text goes into agy's input box, after closing a [panel](#panels-mac-to-phone-not-queued) that holds the keyboard. With a card open that has no write-in option, nothing is typed |
| `key` | `key`: `enter`, `esc`, `up`, `down`, `left`, `right`, `tab`, `shift-tab`, `backspace`, `ctrl-c`; `page-up`, `page-down` with the `panel` feature | that key, encoded for agy's current keyboard mode (kitty `CSI u` forms for `esc` and `ctrl-c` when agy turned on kitty flag 1; `CSI 5 ~` and `CSI 6 ~` for the page keys) |
| `panel_action` | `action`, `panel_id` (both required); with the `panel` feature | the key of that [panel action](#panels-mac-to-phone-not-queued), while that panel is still on screen; otherwise nothing, and `panel_stale` |

**Answers are tied to their card.** An `option`, and a `text` that answers a
write-in box, must carry the `card_id` of the card they answer:

- An `option` without `card_id` is refused with `error` code
  `card_required`, whether or not a card is open. So is a `text` without
  `card_id` while the open card has a write-in option (or its write-in box is
  open). Nothing is typed.
- With `card_id`, the input is applied only while that card is still the
  session's open card and nobody has answered it yet. Otherwise nothing is
  typed and the sender gets `error` with code `card_stale`.

Both errors name the session; `card_stale` also names the card the input
named:

```json
{"type":"error","code":"card_required","message":"an answer must name its card (card_id)","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}
```

```json
{"type":"error","code":"card_stale","message":"this card was already answered","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","card_id":"c3"}
```

Without the check, a late answer from a second phone (option 4) would type
`4` into whatever agy shows next, possibly another card. The daemon refuses a
`card_id` that is not the session's open card. The wrapper checks again,
because only it knows whether the card was just answered by another phone or
at the Mac's keyboard: the first answer it applies marks the card answered
at once, before agy redraws. Choosing a write-in option only opens the text
box; the answer is the `text` with `submit` that follows. A card that agy
still shows 3 s after an answer can be answered again (agy did not take the
first one).

The phone shows `Already answered on another device or at the Mac` and drops
that card from its view until the next `card` event. Raw `key` input, and
`text` sent while no write-in card is open, are terminal keystrokes: they
need no `card_id` and are not gated.

Input or `subscribe` for an unknown or ended session gets `error` with code
`unknown_session` (it does not name the session). The connection stays open.
After the `welcome`, only `revoked` and `unpaired` are followed by a close.
Other errors (`unknown_session`, `card_required`, `card_stale`,
`panel_open`, `panel_stale`, `bad_request`) leave the connection open.

### Forgetting a phone

When the user forgets a Mac on the phone, the phone first sends, on its
authenticated connection:

```json
{"type":"unpair"}
```

The daemon removes the device (as if revoked in the menu), replies, and
closes the connection. Other connections of the same device get `revoked`.

```json
{"type":"unpaired"}
```

If the Mac cannot be reached, or does not reply within a few seconds, the
phone forgets the Mac anyway. The Mac then keeps the phone in its list of
paired phones until it is revoked from the menu (`Paired phones` >
`Revoke ...`) or with `agy-pocket revoke`.

### Notifications (phone)

| Event | Channel | Importance |
| --- | --- | --- |
| `session_started` (not `resumed`) | New session | default |
| `card` (new `id` only) | Needs input | high |
| `finished` | Finished | default |

Each session has at most one alert; a later one replaces it. `card_resolved`
removes a "needs input" alert, and `session_ended` removes the session's
alert of any kind. A card that the phone first sees in a `welcome` snapshot
(its event was dropped from a full queue) may get a notification too; the
app does not notify for it.

## 2. Local link (Unix socket)

Path: `<state dir>/daemon.sock`. The state directory is
`~/Library/Application Support/agy-pocket/` (mode 0700). Newline-delimited
JSON, one message per line.

### Wrapper session

The wrapper opens the socket and sends:

```json
{"type":"wrapper_hello","v":1,"session":{"id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","cwd":"/Users/me/src/shop","project":"shop","started_at":1795955930322,"state":"starting","card":null}}
```

Then it sends `state`, `card`, `card_resolved`, `finished`, `screen`,
`chat_snapshot`, `chat_append`, `chat_update`, `panel` and `session_ended`
messages in the phone-link shapes above, without `seq` (the daemon assigns
it). The wrapper builds the chat; it sends it whole (`chat_snapshot`) after
every `wrapper_hello`, then the changes. It sends the current `panel` (null
when none is open) after every `wrapper_hello` too. The daemon keeps a copy for the snapshots
it sends to phones, and passes on only what changed it. The daemon sends phone input down with a request number:

```json
{"type":"input","input":{"kind":"option","index":2,"card_id":"c4"},"req":7}
```

The wrapper answers every `input` that has a `req` with `input_result`.
`error` is absent when the input was applied. It is `card_required` for a
card answer without `card_id`, and `card_stale` when the input named a card
that is not the open, unanswered one; in both cases nothing was typed. The
daemon passes the error on to the phone that sent the input. Free text is
answered once it was typed, which can take up to about 2 s while a panel
closes, or with `panel_open` (or `card_required`) when it was not typed. A
`panel_action` is answered once its key was typed, or with `panel_stale`.

```json
{"type":"input_result","req":7}
{"type":"input_result","req":8,"error":"card_stale"}
```

If the socket closes before `session_ended`, the daemon ends the session with
`exit_code: null`, unless the wrapper has already registered the same session
on a new connection.

**Reconnecting.** If the daemon goes away while agy runs (the menu-bar app
quit, crashed or restarted), agy keeps running. The wrapper tries to connect
again after 0.5 s, doubling the wait up to 5 s, and never gives up. On
reconnect it sends `wrapper_hello` again with the same session `id`,
`started_at`, its current `state` and `card`, and `"resumed": true`, then the
current `screen` and the whole chat (`chat_snapshot`). Events that happened
while no daemon was running are not replayed; the new hello carries the
session's current state and card, and the wrapper kept the chat. The daemon
announces the session with a `session_started` that has `"resumed": true`.

```json
{"type":"wrapper_hello","v":1,"resumed":true,"session":{"id":"9a8b7c6d5e4f30211f2e3d4c5b6a7980","cwd":"/Volumes/work/blog","project":"blog","started_at":1795955930322,"state":"working","card":null}}
```

A wrapper that started while no daemon was running `exec`s agy directly (see
the top of `wrapper.rs`). That agy never shows up on the phone, even after the
daemon starts. Run `agy` again once the app runs.

### Control commands (CLI)

```json
{"type":"control","cmd":"pair_token"}
```
reply:
```json
{"type":"pair_payload","uri":"agypocket://pair?v=1&name=...","expires_at":1795956530322}
```

```json
{"type":"control","cmd":"status"}
```
reply:
```json
{"type":"status","mac_name":"Studio Mac","port":47347,"sessions":[{"id":"...","project":"shop","state":"idle"}],"devices":[{"device_id":"d_3Jk9Qm2LxV8aPz1R","name":"Pixel 8","paired_at":1795955000000,"connected":true}]}
```

```json
{"type":"control","cmd":"revoke","device_id":"d_3Jk9Qm2LxV8aPz1R"}
```
reply:
```json
{"type":"ok"}
```
