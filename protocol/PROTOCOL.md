# agy-pocket protocol, version 1

Two links:

1. **Phone link**: the Android app talks to the Mac daemon (`agy-pocket app`)
   over a TLS 1.3 WebSocket on the LAN.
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
| `addrs` | comma-separated `ipv4:port` candidates (the Mac's LAN addresses) |
| `fp` | certificate pin: base64url, no padding, of SHA-256 over the cert DER (43 chars) |
| `t` | pairing token: 32 random bytes, base64url, no padding (43 chars). Single use, valid 10 minutes |

Example:

```
agypocket://pair?v=1&name=Studio%20Mac&addrs=192.168.1.20:47347,10.0.0.5:47347&fp=q3uS0n2x8P0r5s2u9DkqQ6m3W1yQxQv1kR0bZ8eYJ0A&t=Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg
```

The phone tries each address in order and keeps the first one that connects
and matches the pin.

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
  "epoch": "e_Lw0q8Rk2",
  "last_seq": 57,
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
| `unknown` | none of the above (for example a slash-command menu) |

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
{"type":"unsubscribe","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}
```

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

### Input (phone to Mac)

```json
{"type":"input","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","input":{"kind":"option","index":4}}
{"type":"input","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","input":{"kind":"text","text":"Teal","submit":true}}
{"type":"input","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","input":{"kind":"key","key":"shift-tab"}}
```

| `input.kind` | Fields | What the wrapper types |
| --- | --- | --- |
| `option` | `index` | the option's digit (agy confirms at once, no Enter). For a card without numbers (trust), or an index above 9, it moves the highlight with Up/Down and presses Enter. The deny path is the `No, ...` option's digit, never Esc. Both end the turn, but only the digit records a denial and gets agy's `ready for input` bell |
| `text` | `text`, `submit` | If the open card has a write-in option, it first opens the write-in box (that option's digit) and waits for it. Then it types `text`, then Enter if `submit` is true. With no card open, the text goes into agy's input box |
| `key` | `key`: `enter`, `esc`, `up`, `down`, `left`, `right`, `tab`, `shift-tab`, `backspace`, `ctrl-c` | that key, encoded for agy's current keyboard mode (kitty `CSI u` forms for `esc` and `ctrl-c` when agy turned on kitty flag 1) |

Input or `subscribe` for an unknown or ended session gets `error` with code
`unknown_session` (it does not name the session). The connection stays open.
After the `welcome`, only `revoked` is followed by a close. Other errors
(`unknown_session`, `bad_request`) leave the connection open.

### Notifications (phone)

| Event | Channel | Importance |
| --- | --- | --- |
| `session_started` | New session | default |
| `card` (new `id` only) | Needs input | high |

A card that the phone first sees in a `welcome` snapshot (its event was
dropped from a full queue) may get a notification too; the M1 app does not
notify for it.
| `finished` | Finished | default |

## 2. Local link (Unix socket)

Path: `<state dir>/daemon.sock`. The state directory is
`~/Library/Application Support/agy-pocket/` (mode 0700). Newline-delimited
JSON, one message per line.

### Wrapper session

The wrapper opens the socket and sends:

```json
{"type":"wrapper_hello","v":1,"session":{"id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","cwd":"/Users/me/src/shop","project":"shop","started_at":1795955930322,"state":"starting","card":null}}
```

Then it sends `state`, `card`, `card_resolved`, `finished`, `screen` and
`session_ended` messages in the phone-link shapes above, without `seq` (the
daemon assigns it). The daemon sends phone input down as:

```json
{"type":"input","input":{"kind":"option","index":2}}
```

If the socket closes before `session_ended`, the daemon ends the session with
`exit_code: null`.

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
