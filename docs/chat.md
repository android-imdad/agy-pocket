# The chat view

The phone can show an agy session as a chat: your prompts, agy's replies,
compact tool rows, and agy's open prompt card as the newest bubble. agy has
no interface that hands out its conversation, and agy-pocket does not read
agy's files, so the Mac rebuilds the chat from what agy draws in the
terminal. This page explains how, and where that falls short. The wire
format is in [PROTOCOL.md](../protocol/PROTOCOL.md#chat-view-mac-to-phone-not-queued).

## Where it comes from

The wrapper (`agy-pocket run`) already runs agy's output through a virtual
terminal to spot prompt cards. The chat is built from that terminal's
screen: its rows, and the colour and weight of each character
(`mac/core/src/chat.rs`). It reads nothing else, neither agy's conversation
files under `~/.gemini` nor its logs. agy runs unmodified, and the Mac sends agy
no keys for the chat's sake. It never expands tool output and never scrolls.

The chat lives in the wrapper's memory, with a copy in the menu-bar app's
memory for phones that subscribe later, for as long as the session runs.
Neither writes it to disk. When agy exits, the chat is gone.

## Reading one screen

agy 1.5.20 draws its transcript from the top of the screen down, and its
input box (or an open card) at the bottom. The Mac takes the rows above the
input box, or above the card's title, and leaves out:

- agy's header: the logo, the `Antigravity CLI` version, the signed-in
  account, the model and the folder. agy draws the logo above those rows,
  or beside them when they fit. The Mac recognises the header by its title
  and account rows, and remembers its rows, so it also skips the end of the
  header once the top has scrolled away;
- the spinner row, `└ Tip:` rows, token counts
  (`4.8k in | 1.8k out | 1.3k thinking`) and the `/artifact to review`
  counter.

The rest becomes messages:

| On screen | In the chat |
| --- | --- |
| a 60-column rule, then `> prompt` in bold blue; wrapped rows go on at column 2 | `user` |
| `> /artifact`, `> Teal` (a slash command, the answer to a question card) | `user` |
| `> [Rejected] implementation_plan.md` | `notice` |
| `● Name(args) (ctrl+o to expand)` | `tool`; the dot's shape and colour give the status |
| `? Which colour do you prefer?` | `tool`, named `Question`; `waiting` while its card is open, then `done` |
| `  ⎿  Review submitted` | `notice` |
| rows indented 2 | `agent` |

In agy's replies, the Mac joins the rows agy wrapped: a row continues the
one above when its first word would not have fitted there (agy wraps three
columns short of the terminal's width). Other rows stay lines of their own.
Rows starting with `•` are list items, `1.` rows numbered items, and rows
indented 4 a code block (agy draws code blocks without fences). Bold text
becomes `**bold**`, text in agy's colour for inline code becomes
`` `code` ``, and everything else is escaped, so the phone shows what agy
showed.

## Keeping it across screens

agy scrolls its transcript: as a reply grows, older rows leave the top of
the screen. So the Mac adds up what it sees. After output has been quiet for
60 ms, and every 250 ms while agy streams, it lines the messages on screen
up with the ones it has kept:

- The top message on screen may be the end of one whose start has scrolled
  off. It is matched by its words, from any word, not by its rows.
- The kept messages after it are matched in order, and new ones after the
  last match are added.
- A reply that is still streaming is updated in place, under the same id.
  agy sometimes streams Markdown raw and draws it again once it is complete
  (`[hello.txt](file:///...)` becomes `hello.txt`), so the newest reply is
  also matched by its place.
- While a turn runs, agy shows one tool row at a time and replaces it with
  the next. The tool rows that leave the screen that way stay in the chat.

Because messages are compared by their words rather than their rows, a
terminal resize, after which agy wraps the same text at other places, adds
nothing to the chat.

When what is on screen cannot be lined up with what was kept, and the screen
does not show the start of the conversation (agy's header), the Mac adds a
`gap` message and carries on from what the screen shows. It waits
for a frame drawn after output went quiet, or for a second frame that does
not line up either, so a half-drawn frame causes no gap. When the screen
shows a conversation from its start that does not match the kept one, the
conversation was cleared (`/clear`), and a `divider` goes in before the new
one.

## Panels and the `/` menu

Some slash commands open a panel under agy's input box that takes every key
until Esc closes it: `/usage` shows the quota as a long text that scrolls,
`/model` a picker, `/artifact` a review of the artifacts agy wrote. A panel
adds nothing to the transcript, and a tall one pushes the input box to the
top of the screen, leaving a row or two of the conversation above it. The
`/` menu that opens while you type a command does the same when one of its
entries has a long description. So while either is open the Mac does not
read the screen for the chat; the chat carries on where it was once it
closes.

The phone shows an open panel as a card at the end of the chat: its title,
its rows as agy drew them (in monospace, bars of block characters drawn
shorter so their numbers fit), agy's key hint, and a Close button that sends
Esc. A panel that scrolls on the Mac gets Page up and Page down buttons; the
keys bar's arrows scroll it a line at a time, or move through a picker's
list. The top bar says "Panel open".

A panel's own keys are buttons on the card, in the order agy lists them
in its key hint row. In the `/artifact` review they are Approve (`y`),
Reject (`n`), Approve all (`shift+a`) and Preview (`p`), so a plan review
can be approved or rejected from the phone; in the `/model` picker, Select
(Enter). The close button carries agy's name for Esc: Done, Go Back or
Close. Keys that move around (arrows, page keys, Tab), `ctrl+` keys
(`ctrl+g` opens an editor on the Mac) and keys the Mac doesn't recognise
get no button. A button presses its key only while the same panel is still
on the Mac's screen. If the panel changed or closed in the meantime, nothing
is pressed and the phone says so. In the recording, deciding the review's
last item closed it, and agy posted `Review submitted` and the decision
(`[Rejected] implementation_plan.md`) to the conversation.

The Mac recognises a panel by its last rows, whatever command opened it: a
key hint row that names `esc` with a verb (`esc Close`, `esc Go Back`,
`esc Done`), with only agy's status line under it. The session's state is
`unknown` while one is open.

Text you send while a panel is open never goes into it. The Mac presses Esc
first, waits for agy's input box to come back, then types your text and
Enter. If the panel is still there after 2 s, nothing is typed and the
phone says so. A `y` typed in the reply box therefore reaches agy as a
message, after the review has closed. In the `/artifact` review, Esc is
Done. No recording shows what Done does to items still undecided.

## The `/` list

When you type `/` in the reply box, the phone lists agy's slash commands
with their descriptions, narrowed as you type. A tap puts the command in
the box followed by a space, the way agy completes a command itself, and
Send runs it. The list holds only the commands agy 1.5.20 ships with, which
the Mac helper sends when the phone connects. Your own skills and commands
are not in it, and the phone never learns them; type those in full.

Typed by hand, a full name runs too (a recording shows it for `/artifact`).
A partial name (`/usa`) is completed in agy's input box but not run, as at
the Mac's keyboard; press Enter in the keys bar to run it.

## Limits

- Tool output that agy shows collapsed (`ctrl+o to expand`, its default) is
  not on the screen, so it is not in the chat. The tool row shows that the
  tool ran and how it ended; what it printed is missing.
- Rows that scroll past faster than the Mac looks are missed. The Mac looks
  every 250 ms while agy streams, so a reply has to move a whole screen in
  that time to lose rows. A large block drawn at once can do that (a long
  listing printed in one frame), and leaves a `gap`.
- The chat is read from rendered text. Markdown that agy renders but the
  subset lacks (headings, tables, links) comes through as the text agy drew.
  Inline code is recognised by agy's colour for it, which another theme or
  agy version could change. A short line after a row that agy happened to
  fill to the edge looks like a wrapped row, and is joined to it.
- The screen grammar is agy 1.5.20's, recorded on the alternate screen at
  120 columns; agy's inline rendering mode is untested. Unknown rows at
  column 0 become notices.
- Output that agy draws while a panel or the `/` menu is open, and that
  scrolls past before it closes, is missed and leaves a `gap`.
- A session keeps at most 5000 messages and 2 MiB of text, oldest first
  out. One message keeps at most 256 KiB, its start first out.
