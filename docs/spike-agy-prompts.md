# Spike: how agy 1.5.20 asks for input in a PTY

Phase 0 question: does `agy` ring the terminal bell when it needs input, and
what do its prompts look like on the screen? This doc records what four real
sessions showed. The raw evidence is in
[`mac/fixtures/agy-1.5.20/`](../mac/fixtures/agy-1.5.20/README.md).

## Short answer

- Yes, agy rings BEL (0x07) in a PTY. Every standalone BEL is followed
  at once by an OSC 9 desktop notification whose text says why:
  - `ESC ] 9 ; Antigravity CLI needs tool confirmation BEL` for command
    approvals, file approvals and the question tool.
  - `ESC ] 9 ; Antigravity CLI is ready for input BEL` when a turn ends.
- The bell comes before the prompt is drawn. At the BEL offset the screen
  still shows the spinner. The prompt card follows in the same write burst,
  within 1 to 2 ms in every capture. The parser has to wait for the frame to
  finish before it reads the screen.
- The same bell rings when a turn finishes, so a bell alone does not mean
  an approval is waiting.
- Some state changes never ring. The workspace-trust dialog, a turn
  interrupted with Esc, and the moment a card is answered all change the
  screen without a bell (the next bell comes at the end of the turn), so a
  card answered at the Mac gives the phone no signal. The helper needs screen-based state detection as well as
  the bell.
- Auto mode is agy's default and asks for almost nothing. In Auto mode,
  `echo hello` and even `rm hello.txt` inside the workspace ran without a
  prompt, and the only bell was the end of the turn. The Auto-mode
  placeholder says edits are auto-approved too; I did not try a file write
  in Auto mode. To capture
  approval cards I switched the session to Default mode with Shift+Tab
  (session-only; settings.json was not touched by it).

## How the captures were made

- Tool: `mac/tools/capture` (`agy-capture`), a throwaway Rust binary. It runs
  agy in a `portable-pty` PTY at 120x40, logs every output byte with a
  timestamp, logs every input byte with the output offset at which it was
  sent, and records each BEL, OSC and terminal query through a `vte` parser.
  Keys were scripted through a FIFO, one keypress or text run per write.
- agy ran unmodified from `~/.local/bin/agy` in a throwaway folder under the
  scratchpad. The only flag was `--mode plan` for session s2. The launcher
  removed the harness's own variables (`CLAUDE*`, `AI_AGENT`, API keys) so
  agy saw roughly what a Ghostty shell gives it: `TERM=xterm-ghostty`,
  `TERM_PROGRAM=ghostty`, `COLORTERM=truecolor`. agy reads `AI_AGENT`, so
  leaving it set could have changed its behavior.
- No agy session, conversation or brain files were read. Everything here
  comes from PTY output, `agy --help`, the changelog and strings in the agy
  binary.

| Session | Terminal profile | Mode | What it covered |
| --- | --- | --- | --- |
| s1 | basic: the capture answered DSR, DA and OSC 11 only | Auto, then Default | trust prompt, Auto-mode turn, command approval, file creation, question with write-in, exit |
| s2 | ghostty-like: alacritty_terminal answered every query, including DECRQM `?2026` and the kitty `CSI ? u` query | `--mode plan` | plan-mode command card, plan artifact, `/artifact` review, reject |
| s3 | ghostty-like | Auto, then Default | focus-in/out, Auto-mode `rm`, command approval answered with Esc |
| s4 | `TERM=xterm-256color TERM_PROGRAM=Apple_Terminal` | Auto | one trivial turn, to see whether OSC 9 depends on the terminal |

Nine short model turns in total: four in s1, two in s2, two in s3, one in s4.

## Findings by prompt type

| Prompt type | BEL? | OSC 9 text | When, relative to the render | Stable anchors | Keys |
| --- | --- | --- | --- | --- | --- |
| (a) Workspace trust | No | none | n/a | `Accessing workspace:` (row 0, yellow bold), `Do you trust the contents of this project?`, hint `↑/↓ Navigate · enter Confirm` | Enter confirms the highlighted option (default `Yes, I trust this folder`). Options are not numbered. Down + Enter for `No, exit` (untested) |
| (b) Command approval | Yes | `needs tool confirmation` | BEL, then the card in the same burst (<2 ms) | title `Command` + full-width rule, `Requesting permission for:`, command indented 3, `Run this command?`, options `N. label`, hint `↑/↓ Navigate · tab Amend · ctrl+g edit/expand command`, footer `esc to cancel` | Digit `1` selected and confirmed option 1 at once, without Enter, while the highlight was on option 2 (tested). The other digits presumably work the same. Down moves the `>` highlight (Up untested). Enter confirms the highlight. Esc interrupts the whole turn instead of denying |
| (c) File create | Yes | `needs tool confirmation` | same as (b) | title `Create file` + rule, full path row, diff rows `  1  +  hi`, `Allow creation of this file?`, options `1. Yes, allow creation` / `2. No, deny creation`, hint `↑/↓ Navigate · f full diff` | Enter on the highlighted option 1 created the file (tested). Digits as in (b) (tested on (b) only). `f` opens the full diff |
| (d) Question tool | Yes | `needs tool confirmation` (same text as approvals) | same as (b) | `? <question>` in the transcript, title `Question` + rule, `Question 1/1: <question>`, numbered options ending in `Write-in...`, hint `↑/↓ Navigate · enter Select · esc Skip` | Digit of `Write-in...` (`5`) opened `Your answer:` at once. Plain text typed into it. Enter submitted. Hint row then reads `enter Submit · esc Back` |
| (e) Plan review (`--mode plan`) | No plan-specific bell. The usual `ready for input` bell rings when the plan is written | `is ready for input` | BEL, then the final frame | `<n> artifact · /artifact to review` (yellow bold, right-aligned above the input box), mode label `plan` | `/artifact` + Enter opens the review panel: `Action required (1 left)`, `› □ new implementation_plan.md   open  approve reject`, keys `y`/`n` approve/reject, `shift+a` approve all, `p` preview, `esc` done. `n` (tested) sends `[Rejected] implementation_plan.md` to the agent |
| (f) Idle / finished | Yes, at the end of every completed turn | `is ready for input` | BEL, then the final frame | input box: row 37 starts with `>` between two full-width `─` rules (rows 36 and 38). Footer row 39 starts with `? for shortcuts` | n/a |
| Turn interrupted (Esc) | No | none | n/a | `  ⎿  Interrupted · What should Antigravity CLI do instead?` above the idle input box | n/a |

Plan mode also showed a normal command card (`Run this command?`) before
`ls -la`, with the same bell and OSC 9 as (b).

## Terminal behavior that matters for the helper

### Alternate screen (`altScreenMode`)

The user's settings have `"altScreenMode": "always"`, which the changelog and
`/config` call the `full screen (altscreen)` rendering mode. With it, agy:

- sends `CSI ? 1049 h` before drawing anything and stays on the alternate
  screen for the whole session;
- draws a fixed layout: transcript from the top, a right-aligned status line
  on row 35 when there is one (artifact count, scroll hint), the input box on
  rows 36 to 38 and the footer on row 39 (0-based, at 40 rows);
- leaves with `CSI ? 1049 l` and prints `Resume with -c (or command below):`
  and `agy --conversation=<id>` on the normal screen.

The changelog says the default rendering mode is inline, not alt screen. The
other `altScreenMode` values were not tested, because that needs a settings
change. A parser should therefore check the alt-screen flag and find anchors
by searching from the bottom of the screen, not at fixed rows. In inline mode
the transcript goes to scrollback, so the emulator also needs scrollback.

### Modes and sequences agy uses

Captured in every session's `analysis.json`:

- Startup queries: DECRQM `CSI ? 2026 $ p` (synchronized output) and
  `CSI ? 2027 $ p`, OSC 11 background colour, an unknown `OSC 7501 ; ?`,
  and the kitty keyboard query `CSI ? u`. With `TERM_PROGRAM=Apple_Terminal`
  it sent XTVERSION (`CSI > 0 q`) and DA1 instead of the DECRQM pair.
- Modes it turns on: bracketed paste (`?2004`), focus reporting (`?1004`),
  any-motion mouse with SGR encoding (`?1003`, `?1006`), kitty keyboard flags
  5 (`CSI > 5 u`: disambiguate + report alternate keys), XTMODKEYS
  (`CSI > 4 ; 2 m`) and cursor style `CSI 0 SP q`.
- Drawing: CUP, VPA, HPA (`CSI n \``) and REP (`CSI n b`), scroll
  regions, autowrap toggles (`?7l`/`?7h`) and OSC 8 hyperlinks for file links.
- When the terminal reports `?2026` as supported, every frame is wrapped in
  `CSI ? 2026 h` ... `CSI ? 2026 l`. Without it, frames are bracketed by
  cursor hide/show. agy pushes the kitty flags before it asks whether the
  terminal supports them.
- No window title (OSC 0/2) was set.

### Counting 0x07 bytes is wrong

0x07 also terminates OSC strings, and agy BEL-terminates OSC 8 links, OSC 9
notifications and its OSC 11 query. The full s1 session has 22 bytes of 0x07
and only 7 real bells. The helper must take the bell from a VT parser's
`bell` callback (vte or alacritty_terminal), never from a byte scan.

### The `vt100` crate cannot render agy

`vt100` 0.16 ignores HPA and REP, so the logo, the status line and tool
output come out garbled (`hello` rendered as `ello` with a stray `h`).
`alacritty_terminal` 0.26 renders every capture correctly and also answers DSR, DA, DECRQM, colour
and kitty queries the way a real terminal does. All fixture screens come from
`alacritty_terminal`. The capture tool keeps `vt100` only as an event logger.

### Focus and terminal type do not gate the bell

- After `CSI I` (focus in), the next completed turn still rang BEL and OSC 9
  (s3). Focus out did not change anything either.
- With `TERM_PROGRAM=Apple_Terminal` (s4), BEL and OSC 9 still appeared. OSC 9
  is the only desktop-notification format in the binary (there is no OSC 777
  or OSC 99). The binary also has OSC 9;4 progress sequences, but none were
  seen.

### Keyboard input from the phone

- Plain text, digits, Enter (CR), Down (`CSI B`), Shift+Tab (`CSI Z`) and
  legacy Ctrl+C (`0x03`) all worked in s1, where agy had pushed kitty flags
  but the terminal never took them up.
- In s2 and s3 the emulator took up kitty flags 5, and the kitty encodings
  worked: Esc as `CSI 27 u`, Ctrl+C as `CSI 99 ; 5 u`.
- Not tested: whether a bare legacy ESC byte is still accepted while kitty
  flags are on. A real Ghostty takes up the flags, so the helper should encode
  phone keys from the emulator's current keyboard mode. alacritty_terminal
  tracks that mode.
- Exit: Ctrl+C at idle shows `press ctrl+c again to exit` on row 39. A second
  Ctrl+C exits.

## Per-prompt detail

Excerpts below are from the scrubbed fixture screens (`NN|` is the 0-based
row). Colours come from the `.attrs.txt` files next to each screen.

### (a) Workspace trust

Shown before the main UI for a folder that is not in `trustedWorkspaces`. No
bell, no OSC 9. Enter on `Yes` made agy add the folder to `trustedWorkspaces`
in `settings.json`. That was the only settings change during the spike, and
agy made it, not the capture.

```
00|Accessing workspace:
02|/private/tmp/claude-501/-Users-user1-Documents-projects-antigravity-rem/00000000-0000-0000-0000-
03|000000000000/scratchpad/agy-fixtures-ws
05|Do you trust the contents of this project?
07|Antigravity CLI requires permission to read, edit, and execute files here.
09|> Yes, I trust this folder
10|  No, exit
12|  ↑/↓ Navigate · enter Confirm
13|                                                                                            auto · Gemini 4 Neon · xhigh
```

The selected row starts with `> ` in BrightBlue and the other row with two
spaces in BrightBlack. The path is bold and wraps at 96 columns. The status
line sits right under the dialog, not on the last row.

### (b) Command approval

```
24|● Bash(echo hello) (ctrl+o to expand)
26|Command
27|────────────────────────────────────────────────────────────────────────────────────────────────────────────────────────
29|Requesting permission for:
30|   echo hello
32|Run this command?
33|> 1. Yes, run command
34|  2. Yes, and always allow in this conversation for commands that start with 'echo'
35|  3. Yes, and always allow for commands that start with 'echo' (Persist to settings.json)
36|  4. No, cancel
38|  ↑/↓ Navigate · tab Amend · ctrl+g edit/expand command
39|esc to cancel                                                                                      Gemini 4 Neon · xhigh
```

- The card replaces the input box. `esc to cancel` on row 39 and a
  `↑/↓ Navigate` hint row on row 38 mark an open card.
- Option 3 writes the user's `settings.json`. The phone should label it
  clearly, or hide it.
- Esc did not choose `No, cancel`. It interrupted the turn (see
  `idle-interrupted`). To deny from the phone, send the digit of the `No, ...`
  option.
- Phase 1 live runs showed that `No, cancel` ends the turn too: agy prints
  `⎿  User declined the tool call`, then `⎿  Interrupted · What should
  Antigravity CLI do instead?`. Unlike Esc, it rings `ready for input`.
- The prefix text in options 2 and 3 (`'echo'`) comes from the command, so
  match the option pattern, not the label text.

Other approval questions in the binary that were not captured:
`Allow access to this file?`, `Allow calling this tool?` (MCP),
`Allow administrator elevation?`, `Allow remote debugging?` and
`Allow sandbox bypass for command execution?`. Card titles `Edit file` and
`Delete file` also exist. The same layout is likely, but unverified.

### (c) File create

```
26|● Create(/private/tmp/claude-501/-Users-user1-Docume...000000/scratchpad/agy-fixtures-ws/hello.txt) (ctrl+o to expand)
28|Create file
29|────────────────────────────────────────────────────────────────────────────────────────────────────────────────────────
31|/private/tmp/claude-501/-Users-user1-Documents-projects-antigravity-rem/00000000-0000-0000-0000-000000000000/scratchpad/
32|  1  +  hi
34|Allow creation of this file?
35|> 1. Yes, allow creation
36|  2. No, deny creation
38|  ↑/↓ Navigate · f full diff
39|esc to cancel                                                                                      Gemini 4 Neon · xhigh
```

- The tool line elides the middle of long paths with `...`. The path row is
  clipped at the right edge, not wrapped, so neither gives a reliable full
  path at narrow widths.
- Diff rows are `  <line>  +  <text>`, with `+` in green on a `#0e340f`
  background.

### (d) Question tool

```
25|? Which colour do you prefer?
27|Question
28|────────────────────────────────────────────────────────────────────────────────────────────────────────────────────────
30|Question 1/1: Which colour do you prefer?
32|> 1. (Recommended) Blue
33|  2. Green
34|  3. Red
35|  4. Yellow
36|  5. Write-in...
38|  ↑/↓ Navigate · enter Select · esc Skip
```

After `5`:

```
25|Question 1/1: Which colour do you prefer?
27|  1. (Recommended) Blue
...
31|> 5. Write-in...
33|  Your answer:
34|  Teal
38|  enter Submit · esc Back
```

- OSC 9 is the same as for tool approvals. Only the screen tells a question
  from an approval.
- `Question 1/1` implies multi-question forms. Multi-select was not seen.
- Opening Write-in scrolled the card up 5 rows, which is another reason to
  find anchors by search, not by fixed rows.
- Typed text was sent as plain bytes and worked. Bracketed paste is on, so
  longer phone replies could be wrapped in `CSI 200 ~` ... `CSI 201 ~`
  (untested).
- Untested: a digit on a normal option (does it submit at once, as in (b)?),
  and Esc (`Skip`).

### (e) Plan mode

`--mode plan` gives the placeholder
`Plan mode: research & plan only (shift+tab to cycle)` and the mode label
`plan`. The agent asked before `ls -la` (a normal command card and bell),
wrote `implementation_plan.md` as an artifact, and rang the normal
`ready for input` bell:

```
20|  I have created the implementation plan in
21|  ~/.gemini/antigravity-cli/brain/<id>/implementation_plan.md. Please review and let
22|  me know if you'd like me to proceed.
35|                                                                                        1 artifact · /artifact to review
39|? for shortcuts                                                                             plan · Gemini 4 Neon · xhigh
```

Review is user-initiated. `/artifact` + Enter opened a panel below the input
box, with no bell:

```
34|Action required (1 left)
35|› □ new implementation_plan.md   open  approve reject
37|Keyboard: ↑/↓ Navigate  y/n Approve/reject  shift+a Approve all  p Preview  ctrl+g open in editor  esc Done
```

`n` posted `[Rejected] implementation_plan.md` as a user turn. The agent
replied and the `ready for input` bell rang again. For the phone, "plan ready"
is an idle state plus the `N artifact · /artifact to review` anchor. The plan
text lives in agy's brain folder, which the helper must not read, so showing
it means opening the artifact viewer in the PTY (`p Preview`). That was not
explored here.

### (f) Idle, working, finished

| State | Screen |
| --- | --- |
| Idle | row 37 `>` (empty) or the mode placeholder (`Auto mode: edits & safe commands auto-approved (shift+tab to cycle)`), rules on rows 36 and 38, row 39 `? for shortcuts` plus the mode label (`auto` yellow, `plan` BrightBlue, Default mode has no label) |
| Working | a braille spinner row such as `⣻  Working...` and a `└ Tip: ...` row above the input box, row 39 `esc to cancel` |
| Card open | input box replaced by the card, row 38 hint row starting `↑/↓`, row 39 `esc to cancel` |
| Finished | BEL + OSC 9 `ready for input`, then the idle layout |
| Interrupted | idle layout plus `⎿  Interrupted · ...`, no bell |
| Exit pending | row 39 `press ctrl+c again to exit` |
| Session start | logo, `Antigravity CLI 1.5.20`, account e-mail and plan, model, working directory, then the idle box. The trust dialog comes first in an untrusted folder |

The startup banner shows the Google account e-mail, so logs and fixtures need
scrubbing. The phone mirror would show it too.

## Recommendation for the parser

1. Feed the PTY output to `alacritty_terminal` (vte-based).
   Keep its `Term` as the single source for the screen grid, cursor, alt-screen
   flag and keyboard mode. Pass agy's queries through to the real terminal in
   normal use, and let the emulator answer only when no terminal is attached.
2. Take bells from the emulator's `Bell` event, never from a
   byte scan, and parse OSC 9 text from the same stream. Treat
   `needs tool confirmation` as "a card is about to appear" and
   `is ready for input` as "turn finished". Keep the bare BEL as a fallback
   for future versions that change the text.
3. Settle before parsing. After a trigger, wait for the end of the next
   synchronized frame (`?2026l`), or for 50 to 100 ms without output, capped
   at about 500 ms. Then parse.
4. Run a screen state machine alongside the bells. Parse a settled screen on
   every quiet period (throttled), and classify it as idle, working,
   card-open, interrupted or exit-pending from the bottom-row anchors above.
   This covers the cases that never ring: the trust dialog, Esc, a card
   answered at the Mac, a plan artifact waiting for review, and users with
   `notifications` off.
5. To parse a card, search upward from the bottom. Find the hint row
   (`^  ↑/↓ Navigate` or `^  enter Submit`), then option rows matching
   `^(> |  )(\d+)\. (.+)$` (`>` marks the highlight), then the question (a bold
   line ending in `?`, or `Question i/n: ...`), then the title (yellow bold,
   followed by a full-width `─` rule: `Command`, `Create file`, `Question`,
   and likely `Edit file` and `Delete file`). Keep the body rows between the
   rule and the question (command text, path, diff) as raw detail. The trust
   dialog is the one card without numbered options.
6. To answer a numbered option, send the digit alone. For Write-in send
   its digit, then the text, then CR. Never send Esc to deny, because it
   interrupts the turn. Use the `No, ...` option's digit. Encode Esc and Ctrl
   keys from the emulator's kitty flags (`CSI 27 u` when flag 1 is set).
7. Keep the PTY at the real terminal's size, so the phone mirror and
   the parser see the same grid as the user's terminal. All captures were at
   120x40. Wrapping and clipping at narrow widths is untested.

## What could undermine the bell-based design

- Auto mode, agy's default, rarely asks. In practice the bell mostly means
  "turn finished". Approval cards appeared in Default and plan mode. The
  changelog says Auto mode still asks before irreversible actions, but I
  could not find a harmless way to trigger one. accept-edits was not tried.
- The bell comes before the prompt is drawn. Parsing at the BEL offset
  sees the spinner, not the card.
- Several changes never ring: the trust dialog, Esc interrupts, cards
  answered at the Mac, the artifact review panel.
- Questions and approvals share one OSC 9 text, so OSC 9 alone cannot tell
  them apart.
- Bells depend on `notifications: true`. Untested with `false`, because
  that needs a settings change. Expect no bell and no OSC 9 then, so screen
  detection is the backstop.
- Mirroring passes the bell through. The Mac terminal still receives the BEL
  and the OSC 9 notification. That is expected, since agy runs unmodified.
- Untested surfaces: inline rendering mode, narrow terminals,
  multi-question forms, edit and delete approvals, MCP and sandbox-bypass
  approvals, legacy ESC while kitty flags are on.

## Spike side effects

- agy added the scratchpad workspace path to `trustedWorkspaces` in
  `~/.gemini/antigravity-cli/settings.json` when the trust dialog was accepted.
  Nothing else in `settings.json` changed (checked with a diff against a
  backup taken before the first session). The entry points at a folder under
  `/private/tmp`, so removing it is safe whenever the user wants.
- Each session ended with agy's resume hint, so agy kept its usual
  conversation records for them. They were not opened.
- The throwaway folder held `hello.txt` for part of s1 and s3. agy deleted it
  again in s3.
