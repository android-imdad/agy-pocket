#!/usr/bin/env python3
"""A stand-in for agy in the integration tests.

It draws agy-like screens on a 120x40 PTY: a working frame, then a command
card with BEL + OSC 9 "needs tool confirmation". It writes whatever bytes
arrive next to the log file named in argv[1], draws the idle screen with
BEL + OSC 9 "ready for input", and exits with status 3.

With argv[1] == "--env LOG", it writes its environment as JSON and exits 0.
With "--winch LOG", it logs its PTY size, waits for SIGWINCH and logs it again.
With "--linger LOG", it behaves as the default but, after the first input,
keeps reading for 1.5 s and logs everything that arrived, so a test can check
that a second answer typed nothing.
"""
import json
import os
import sys
import time
import tty

if sys.argv[1] == "--env":
    with open(sys.argv[2], "w") as f:
        json.dump(dict(os.environ), f)
    sys.exit(0)

if sys.argv[1] == "--winch":
    # Log the PTY size, wait for SIGWINCH, log the new size.
    import signal

    def size():
        s = os.get_terminal_size(0)
        return f"{s.columns}x{s.lines}"

    got = []
    signal.signal(signal.SIGWINCH, lambda *_: got.append(1))
    with open(sys.argv[2], "w") as f:
        f.write(size() + "\n")
    deadline = time.time() + 10
    while not got and time.time() < deadline:
        time.sleep(0.02)
    with open(sys.argv[2], "a") as f:
        f.write(size() + "\n")
    sys.exit(0)

linger = sys.argv[1] == "--linger"
log = sys.argv[2] if linger else sys.argv[1]
fd = sys.stdin.fileno()
tty.setraw(fd)
RULE = "─" * 120


def out(s):
    os.write(1, s.encode("utf-8"))


def frame(rows):
    out("\x1b[H\x1b[2J" + "".join(f"\x1b[{r + 1};1H{t}" for r, t in sorted(rows.items())))


working = {34: "⣻  Working...", 36: RULE, 37: ">", 38: RULE, 39: "esc to cancel"}
card = {
    24: "● Bash(echo hi) (ctrl+o to expand)",
    26: "Command",
    27: RULE,
    29: "Requesting permission for:",
    30: "   echo hi",
    32: "Run this command?",
    33: "> 1. Yes, run command",
    34: "  2. No, cancel",
    38: "  ↑/↓ Navigate · tab Amend",
    39: "esc to cancel",
}
idle = {20: "  done", 36: RULE, 37: ">", 38: RULE, 39: "? for shortcuts"}

out("\x1b[?1049h\x1b[?2004h")
frame(working)
time.sleep(0.5)
out("\x07\x1b]9;Antigravity CLI needs tool confirmation\x07")
frame(card)
got = os.read(fd, 64)
frame(working)
if linger:
    import select

    deadline = time.time() + 1.5
    while True:
        left = deadline - time.time()
        if left <= 0:
            break
        ready, _, _ = select.select([fd], [], [], left)
        if ready:
            got += os.read(fd, 64)
with open(log, "wb") as f:
    f.write(got)
time.sleep(0.5)
out("\x07\x1b]9;Antigravity CLI is ready for input\x07")
frame(idle)
time.sleep(0.6)
out("\x1b[?2004l\x1b[?1049l")
sys.exit(3)
