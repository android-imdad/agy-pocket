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
With "--chat LOG", it plays a short conversation for the chat view: agy's
header, a prompt, a reply that streams in, a tool row and a second reply line.
Then it waits for a prompt typed into it (up to Enter), draws that as a
second turn with a reply, logs the prompt, and exits with status 3 at the
next key.
With "--panel LOG", it draws the idle screen, waits for a command (up to
Enter), and opens a panel that holds the keyboard, like agy's /usage. It logs
what arrived while the panel showed (up to Esc), closes the panel at Esc,
waits for the next prompt (up to Enter), logs it, and exits with status 3.
With "--stuck-panel LOG", the panel ignores Esc: it logs everything that
arrives for 4 s, then exits with status 3.
With "--review LOG", it opens a review panel like agy's /artifact review, with
y/n and other keys in its hint row. It redraws the panel at every key, logs
what arrived up to Esc, closes the panel, logs what arrives in the next
1.5 s, and exits with status 3.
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

if sys.argv[1] == "--chat":
    fd = sys.stdin.fileno()
    tty.setraw(fd)

    def out(s):
        os.write(1, s.encode("utf-8"))

    def show(*parts):
        rows = {}
        for p in parts:
            rows.update(p)
        out("\x1b[H\x1b[2J" + "".join(f"\x1b[{r + 1};1H{t}\x1b[0m" for r, t in sorted(rows.items())))

    G, U, B, N = "\x1b[90m", "\x1b[1;34m", "\x1b[1m", "\x1b[0m"
    rule = G + "─" * 120 + N
    sep = G + "─" * 60 + N
    header = {
        1: "      ▄▀▀▄",
        2: "  ▄▀▀      ▀▀▄",
        4: "  \x1b[1;94mAntigravity CLI 9.9.9",
        5: "  someone@example.com (Google AI Pro)",
        6: G + "  Model (High)",
        7: G + "  /tmp/project",
    }

    def box(footer):
        return {36: rule, 37: "\x1b[94m>", 38: rule, 39: G + footer}

    working = {34: "⣻  Working..."}
    turn1 = {9: sep, 10: U + "> Say hi"}
    out("\x1b[?1049h")
    show(header, box("? for shortcuts"))
    time.sleep(0.4)
    show(header, turn1, working, box("esc to cancel"))
    time.sleep(0.3)
    show(header, turn1, {12: "  Hi! I am"}, working, box("esc to cancel"))
    time.sleep(0.3)
    reply = {
        12: f"  Hi! I am {B}fake{N}.",
        14: "\x1b[32m●\x1b[0m \x1b[1;33mBash\x1b[0m(echo hi) (ctrl+o to expand)",
        16: "  Done.",
    }
    out("\x07\x1b]9;Antigravity CLI is ready for input\x07")
    show(header, turn1, reply, box("? for shortcuts"))
    typed = b""
    while not typed.endswith(b"\r"):
        typed += os.read(fd, 64)
    prompt = typed[:-1].decode("utf-8")
    turn2 = {18: sep, 19: U + "> " + prompt, 21: "  Second reply."}
    show(header, turn1, reply, turn2, working, box("esc to cancel"))
    time.sleep(0.3)
    out("\x07\x1b]9;Antigravity CLI is ready for input\x07")
    show(header, turn1, reply, turn2, box("? for shortcuts"))
    with open(sys.argv[2], "w") as f:
        f.write(prompt)
    os.read(fd, 64)
    out("\x1b[?1049l")
    sys.exit(3)

if sys.argv[1] == "--review":
    import select

    fd = sys.stdin.fileno()
    tty.setraw(fd)

    def out(s):
        os.write(1, s.encode("utf-8"))

    def show(rows):
        out("\x1b[H\x1b[2J" + "".join(f"\x1b[{r + 1};1H{t}" for r, t in sorted(rows.items())))

    rule = "─" * 120
    status = " " * 100 + "plan · Model · high"
    idle = {30: rule, 31: ">", 32: rule, 39: "? for shortcuts" + status[15:]}
    hint = ("Keyboard: ↑/↓ Navigate  y/n Approve/reject  shift+a Approve all  p Preview"
            "  ctrl+g open in editor  esc Done")

    def review(marks):
        return {30: rule, 31: ">", 32: rule, 33: "Action required (1 left)",
                34: f"› {marks} new plan.md   open  approve reject", 36: hint, 38: status}

    out("\x1b[?1049h")
    show(idle)
    time.sleep(0.3)
    show(review("□"))
    got = b""
    while b"\x1b" not in got:
        got += os.read(fd, 64)
        show(review("✓" if b"y" in got else "□"))
    show(idle)
    after = b""
    deadline = time.time() + 1.5
    while time.time() < deadline:
        ready, _, _ = select.select([fd], [], [], max(0, deadline - time.time()))
        if ready:
            after += os.read(fd, 64)
    with open(sys.argv[2], "wb") as f:
        f.write(got + b"\n" + after)
    out("\x1b[?1049l")
    sys.exit(3)

if sys.argv[1] in ("--panel", "--stuck-panel"):
    fd = sys.stdin.fileno()
    tty.setraw(fd)

    def out(s):
        os.write(1, s.encode("utf-8"))

    def show(rows):
        out("\x1b[H\x1b[2J" + "".join(f"\x1b[{r + 1};1H{t}" for r, t in sorted(rows.items())))

    rule = "─" * 120
    status = " " * 100 + "auto · Model · high"
    idle = {36: rule, 37: ">", 38: rule, 39: "? for shortcuts" + status[15:]}
    panel = {
        2: rule,
        3: ">",
        4: rule,
        5: "└ Models & Quota",
        7: "  Account: user1@example.com",
        9: "  Weekly Limit Remaining",
        10: "    [█████░░░░░░░░░░░░░░░] 25.00%",
        36: "  (1–12 of 20 lines)",
        38: "  ↑/↓ Scroll · pgup/pgdown Page · esc Close",
        39: status,
    }

    def read_until(end):
        got = b""
        while end not in got:
            got += os.read(fd, 64)
        return got

    out("\x1b[?1049h")
    show(idle)
    command = read_until(b"\r")
    show(panel)
    log = open(sys.argv[2], "wb")
    log.write(command + b"\n")
    if sys.argv[1] == "--stuck-panel":
        import select

        deadline = time.time() + 4
        got = b""
        while time.time() < deadline:
            ready, _, _ = select.select([fd], [], [], max(0, deadline - time.time()))
            if ready:
                got += os.read(fd, 64)
        log.write(got)
        log.close()
        out("\x1b[?1049l")
        sys.exit(3)
    log.write(read_until(b"\x1b") + b"\n")
    show(idle)
    log.write(read_until(b"\r"))
    log.close()
    time.sleep(0.3)
    out("\x1b[?1049l")
    sys.exit(3)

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
