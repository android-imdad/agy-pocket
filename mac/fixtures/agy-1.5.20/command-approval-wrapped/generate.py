#!/usr/bin/env python3
"""Build this synthetic fixture: output.bin and timeline.jsonl.

Rows 25-39 of the card are verbatim from the M1 emulator run, where option 3
wrapped onto a row of its own ("settings.json)"). The transcript above them,
the earlier frames and the colours follow the recorded 120x40 sessions in
the sibling fixtures, so it replays like a capture: an idle screen, a working
frame, then BEL + OSC 9 "needs tool confirmation" and the card, drawn as
synchronized frames (the ghostty-like profile).

Run it from this directory, then render the screens:

    python3 generate.py
    ../../../tools/capture/target/release/agy-capture render --dir . --cols 120 --rows 40 --at-inputs 1
"""
import json

COLS, ROWS = 120, 40
RULE = "─" * COLS
RESET = "\x1b[m"


def status_line(left, left_style=""):
    right = "Gemini 4 Neon · xhigh"
    pad = COLS - len(left) - len(right)
    return f"{left_style}{left}{RESET}{' ' * pad}\x1b[2m{right}{RESET}"


transcript = {
    12: "\x1b[90m" + "─" * 60 + RESET,
    13: "\x1b[94m>" + RESET + " Run `echo hello from the phone > hello.txt` in the terminal.",
    15: "  I'll run that command for you.",
}
bash_line = (
    "\x1b[33m●" + RESET + " \x1b[33;1mBash" + RESET
    + "\x1b[37m(echo hello from the phone > hello.txt)" + RESET + " \x1b[37m(ctrl+o to expand)" + RESET
)

idle = dict(transcript)
idle.update({
    36: "\x1b[90m" + RULE + RESET,
    37: "\x1b[94m>" + RESET,
    38: "\x1b[90m" + RULE + RESET,
    39: status_line("? for shortcuts", "\x1b[90m"),
})

working = dict(transcript)
working.update({
    23: bash_line,
    34: "⣻  \x1b[94mWorking..." + RESET,
    35: "\x1b[90m└ Tip: Press ? to see keyboard shortcuts." + RESET,
    36: "\x1b[90m" + RULE + RESET,
    37: "\x1b[94m>" + RESET,
    38: "\x1b[90m" + RULE + RESET,
    39: status_line("esc to cancel", "\x1b[90m"),
})

card = dict(transcript)
card.update({
    23: bash_line,
    25: "\x1b[33;1mCommand" + RESET,
    26: "\x1b[90m" + RULE + RESET,
    28: "Requesting permission for:",
    29: "   echo hello from the phone > hello.txt",
    31: "\x1b[1mRun this command?" + RESET,
    32: "\x1b[94m> 1. Yes, run command" + RESET,
    33: "  2. Yes, and always allow in this conversation for commands that start with 'echo hello from the phone > hello.txt'",
    34: "  3. Yes, and always allow for commands that start with 'echo hello from the phone > hello.txt' (Persist to",
    35: "settings.json)",
    36: "  4. No, cancel",
    38: "  \x1b[94;1m↑/↓\x1b[90;22m Navigate · \x1b[94;1mtab\x1b[90;22m Amend · "
        "\x1b[94;1mctrl+g\x1b[90;22m edit/expand command" + RESET,
    39: status_line("esc to cancel", "\x1b[90m"),
})


def frame(rows):
    body = "".join(f"\x1b[{r + 1};1H{text}" for r, text in sorted(rows.items()))
    return ("\x1b[?2026h\x1b[H\x1b[2J" + body + "\x1b[38;3H\x1b[?2026l").encode("utf-8")


chunks = [
    (0, b"\x1b[?1049h\x1b[?25l\x1b[?2004h\x1b[>5u"),
    (5, frame(idle)),
    (2000, frame(working)),
    (6000, b"\x07\x1b]9;Antigravity CLI needs tool confirmation\x07"),
    (6001, frame(card)),
]

out = b""
timeline = []
for t, data in chunks:
    timeline.append({"kind": "out", "t_ms": t, "off": len(out), "len": len(data)})
    out += data
with open("output.bin", "wb") as f:
    f.write(out)
with open("timeline.jsonl", "w") as f:
    for line in timeline:
        f.write(json.dumps(line) + "\n")
print(f"{len(out)} bytes, {len(timeline)} chunks")
