# agy-capture (Phase 0 spike tool)

A throwaway tool that runs a command (agy) in a PTY at a fixed size and
records everything needed to study its prompts. It is not part of the helper.

```sh
cargo build --release
B=target/release/agy-capture

# Start a capture in the background. Keys go in through <out>/in.fifo.
$B run --out /tmp/cap1 --cols 120 --rows 40 --cwd /path/to/workspace -- agy &

$B wait --dir /tmp/cap1 --quiet-ms 2500 --min-ms 3000     # startup settled
$B send --dir /tmp/cap1 'Run `echo hello` in the terminal.' '<sleep:400>' '<enter>'
$B wait --dir /tmp/cap1 --bell-gt 0 --timeout 120         # prints the screen
$B send --dir /tmp/cap1 '1'
$B send --dir /tmp/cap1 '<ctrl-c>' '<sleep:500>' '<ctrl-c>'
```

`run` writes these files into `--out`:

| File | Content |
| --- | --- |
| `raw.bin` | every output byte |
| `chunks.jsonl` | `{t_ms, off, len}` for each PTY read |
| `input.jsonl` | `{t_ms, out_off, src, bytes}` for each write to the PTY |
| `events.jsonl` | standalone BELs, OSC strings, terminal queries and the emulator's replies, first sighting of each unhandled CSI/ESC, mode changes |
| `snapshots/bell-NNN-off*.txt` | the screen at each BEL |
| `screen.txt`, `status.json` | the live screen and state, rewritten after every read |

The screen model is `alacritty_terminal`. It also answers agy's queries
(DSR, DA, DECRQM, OSC 10/11, kitty `CSI ? u`) when stdin is not a terminal.
When `run` is started from a real terminal, stdin is forwarded in raw mode,
output is mirrored to stdout, and the real terminal answers the queries
instead. `vt100` is only used as an event logger, because its callbacks
report every OSC and CSI it sees.

`send` understands `<enter> <esc> <tab> <shift-tab> <up> <down> <left> <right>
<bs> <space> <ctrl-c> <ctrl-d> <focus-in> <focus-out> <sleep:MS>`, plus
literal text with `\r \n \t \e \xNN` escapes. Arrows follow the application
cursor mode. `<esc>` and `<ctrl-c>` use the kitty `CSI u` forms when agy has
turned on the disambiguate flag. `<esc-legacy>` and `<ctrl-c-legacy>` force
the single byte.

`scrub` and `render` turn a capture into a fixture, and `make-fixture.sh`
wraps both, then scans every frame for a leftover user name or e-mail
address (see `mac/fixtures/agy-1.5.20/README.md`). `peek --dir` renders a
live capture's `raw.bin` and prints it.
