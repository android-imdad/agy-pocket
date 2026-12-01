//! The chat view: agy's conversation, rebuilt from what agy draws.
//!
//! agy draws its transcript on the alternate screen and scrolls it as it
//! grows, so older rows leave the screen. [`ChatLog`] reads a frame, takes
//! the transcript part of the screen, turns it into blocks (the user's
//! prompts, agy's replies, tool rows, notices) and lines them up with the
//! messages it has kept:
//!
//! - the top block on screen may be the end of a known message whose start
//!   scrolled off;
//! - the last block may still be growing (a streaming reply), and changes in
//!   place, under the same message id;
//! - blocks after the known ones are new messages;
//! - when the screen cannot be lined up with what is known and it does not
//!   show the start of the conversation, a `gap` message goes in instead of
//!   a guess; a screen that shows a fresh conversation that does not match
//!   (`/clear`) gets a `divider`;
//! - while a panel holds the keyboard (`/usage`, `/model`, see
//!   [`crate::panel`]) or the `/` dropdown is open, the screen is not read:
//!   both push the input box up and can leave only a few rows of the
//!   transcript, cut anywhere. Neither adds to the transcript, so the chat
//!   carries on once they close.
//!
//! Blocks are compared by their words, not by screen rows, so a resize that
//! wraps the same text differently changes nothing.
//!
//! Screen grammar (agy 1.5.20 at 120 columns; `docs/chat.md` has more):
//!
//! ```text
//!       ▄▀▀▄                         <- header: logo, title, account,
//!   Antigravity CLI 1.5.20              model, folder. Never in the chat.
//!   someone@example.com (Google AI Pro) The logo may sit beside them.
//! ────────────────────────────────── <- 60-column rule before a prompt
//! > the user's prompt, wrapped rows  <- user (blue, bold)
//!   continue at column 2
//! ● Bash(ls -la) (ctrl+o to expand)  <- tool row (output collapsed)
//!   agy's reply, indented 2,         <- agent; `•` bullets, code blocks
//!   with **bold** and `code`            indented 4
//!   ⎿  Review submitted              <- notice
//! 4.8k in | 1.8k out | 1.3k thinking <- token stats: skipped
//! ⣻  Working...                      <- spinner: skipped
//! └ Tip: ...                         <- tip: skipped
//! ────────────────────────────────── <- input box (or an open card): the
//! >                                     transcript ends above it
//! ```
//!
//! The chat lives in memory only, capped per session ([`MAX_MESSAGES`],
//! [`MAX_TEXT`]); the oldest messages go first.

use std::collections::hash_map::DefaultHasher;
use std::collections::VecDeque;
use std::hash::{Hash, Hasher};

use unicode_width::UnicodeWidthChar;

use crate::card::{is_blank, is_card_hint, is_rule, parse_trust};
use crate::classify::{input_box, is_spinner};
use crate::palette;
use crate::panel::parse_panel;
use crate::protocol::{ChatBody, ChatMessage, LocalMsg, Run, ToolStatus};

/// Most messages kept per session.
pub const MAX_MESSAGES: usize = 5000;
/// Most text kept per session, in bytes.
pub const MAX_TEXT: usize = 2 << 20;
/// Longest message, in bytes of text. A longer one loses its start.
pub const MAX_MESSAGE_TEXT: usize = 256 << 10;
/// A snapshot part holds at most this much text (and at least one message).
pub const SNAPSHOT_PART_TEXT: usize = 256 << 10;
/// A snapshot part holds at most this many messages.
pub const SNAPSHOT_PART_MESSAGES: usize = 1000;

/// How far back the top block on screen is looked for.
const ANCHOR_WINDOW: usize = 64;
/// Known messages that may be passed over while lining up the screen: agy
/// shows one tool row at a time while a turn runs and replaces it with the
/// next one, so earlier tool rows leave the screen without scrolling.
const SKIP_LIMIT: usize = 8;
/// Remembered header rows.
const HEADER_MEMORY: usize = 16;

// ---------------------------------------------------------------- screen

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
enum Fg {
    #[default]
    Default,
    Blue,
    BrightBlue,
    Gray,
    Green,
    Yellow,
    Red,
    Other,
}

/// The palette colours the grammar uses, as the emulator reports them.
struct Colors {
    blue: String,
    bright_blue: String,
    gray: String,
    green: [String; 2],
    yellow: [String; 2],
    red: [String; 2],
}

impl Colors {
    fn new() -> Colors {
        let hex = |i: u8| palette::hex(palette::indexed(i));
        Colors {
            blue: hex(4),
            bright_blue: hex(12),
            gray: hex(8),
            green: [hex(2), hex(10)],
            yellow: [hex(3), hex(11)],
            red: [hex(1), hex(9)],
        }
    }

    fn class(&self, fg: Option<&str>) -> Fg {
        let Some(fg) = fg else { return Fg::Default };
        if fg == self.blue {
            Fg::Blue
        } else if fg == self.bright_blue {
            Fg::BrightBlue
        } else if fg == self.gray {
            Fg::Gray
        } else if self.green.iter().any(|c| c == fg) {
            Fg::Green
        } else if self.yellow.iter().any(|c| c == fg) {
            Fg::Yellow
        } else if self.red.iter().any(|c| c == fg) {
            Fg::Red
        } else {
            Fg::Other
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
struct Attr {
    bold: bool,
    fg: Fg,
}

impl Attr {
    /// The user's prompt is blue and bold; nothing agy writes is.
    fn is_user(&self) -> bool {
        self.bold && self.fg == Fg::Blue
    }
}

#[derive(Clone, Copy, Debug)]
struct Cell {
    c: char,
    a: Attr,
}

/// One screen row, trailing spaces trimmed.
struct Row {
    cells: Vec<Cell>,
    text: String,
}

fn char_width(c: char) -> usize {
    c.width().unwrap_or(0)
}

impl Row {
    fn blank(&self) -> bool {
        self.cells.is_empty()
    }

    fn indent(&self) -> usize {
        self.cells.iter().take_while(|c| c.c == ' ').count()
    }

    /// The text after the indent (the indent is ASCII spaces).
    fn rest(&self) -> &str {
        &self.text[self.indent()..]
    }

    fn width(&self) -> usize {
        self.cells.iter().map(|c| char_width(c.c)).sum()
    }

    fn first_attr(&self) -> Option<Attr> {
        self.cells.iter().find(|c| c.c != ' ').map(|c| c.a)
    }

    fn first_word_width(&self) -> usize {
        self.cells
            .iter()
            .skip_while(|c| c.c == ' ')
            .take_while(|c| c.c != ' ')
            .map(|c| char_width(c.c))
            .sum()
    }

    fn last_word_width(&self) -> usize {
        self.cells
            .iter()
            .rev()
            .take_while(|c| c.c != ' ')
            .map(|c| char_width(c.c))
            .sum()
    }
}

fn rows_from(lines: &[Vec<Run>], colors: &Colors) -> Vec<Row> {
    lines
        .iter()
        .map(|runs| {
            let mut cells = Vec::new();
            for r in runs {
                let a = Attr {
                    bold: r.b,
                    fg: colors.class(r.fg.as_deref()),
                };
                cells.extend(r.t.chars().map(|c| Cell { c, a }));
            }
            while cells.last().is_some_and(|c| c.c == ' ') {
                cells.pop();
            }
            let text = cells.iter().map(|c| c.c).collect();
            Row { cells, text }
        })
        .collect()
}

/// Where the transcript ends: above the input box, or above an open card,
/// and whether it was a card. `None` for screens without agy's main UI
/// (splash, trust dialog, exit), and while a panel holds the keyboard.
fn region_end(rows: &[Row], texts: &[String], cols: usize) -> Option<(usize, bool)> {
    if parse_trust(texts).is_some() || parse_panel(texts, cols).is_some() {
        return None;
    }
    let input = input_box(texts, cols);
    if let Some((_, bottom)) = input {
        // A list under the input box (the `/` dropdown, with its
        // `↑/↓ Navigate · enter Select · tab Complete` row).
        if texts[bottom + 1..].iter().any(|t| t.starts_with("  ↑/↓")) {
            return None;
        }
    }
    let card = input.is_none();
    let mut end = match input {
        Some((top, _)) => top,
        None => {
            // A card replaces the input box: title, full-width rule, body,
            // options, hint row, `esc to cancel`.
            let footer = texts.iter().rposition(|t| !is_blank(t))?;
            if !texts[footer].trim_start().starts_with("esc to cancel") {
                return None;
            }
            let hint = (footer.saturating_sub(4)..footer)
                .rev()
                .find(|&i| is_card_hint(&texts[i]))?;
            let full = cols.saturating_sub(1).max(20);
            let rule = (hint.saturating_sub(40)..hint).find(|&r| is_rule(&texts[r], full))?;
            (0..rule).rev().find(|&t| !is_blank(&texts[t]))?
        }
    };
    // Right-aligned status just above the box (`1 artifact · /artifact to
    // review`) is not transcript.
    for _ in 0..2 {
        match (0..end).rev().find(|&i| !rows[i].blank()) {
            Some(last) if rows[last].indent() >= (cols / 3).max(20) => end = last,
            _ => break,
        }
    }
    Some((end, card))
}

/// Rows the chat leaves out wherever they are: the spinner, tips, token
/// stats, the artifact counter.
fn is_skipped(row: &Row) -> bool {
    let t = row.text.as_str();
    if is_spinner(t) || t.starts_with("└ ") {
        return true;
    }
    if t.trim_end().ends_with("/artifact to review") {
        return true;
    }
    // `4.8k in | 1.8k out | 1.3k thinking`
    let parts: Vec<&str> = t.split(" | ").collect();
    row.indent() == 0 && parts.len() >= 2 && parts[0].ends_with(" in") && parts[1].ends_with(" out")
}

// ---------------------------------------------------------------- header

fn is_block(c: char) -> bool {
    ('\u{2580}'..='\u{259f}').contains(&c)
}

fn is_logo(t: &str) -> bool {
    let t = t.trim();
    !t.is_empty() && t.chars().all(|c| c == ' ' || is_block(c))
}

/// A header row's text without the logo: when the title, account, model
/// and folder fit, agy draws the logo on their left, on the same rows
/// (`  ▄▀▀▄      Antigravity CLI 1.5.20`).
fn beside_logo(t: &str) -> &str {
    t.trim_start_matches(|c: char| c == ' ' || is_block(c))
        .trim_end()
}

/// `Antigravity CLI 1.5.20`.
fn is_title(t: &str) -> bool {
    let Some(rest) = beside_logo(t).strip_prefix("Antigravity CLI") else {
        return false;
    };
    let rest = rest.trim();
    rest.is_empty()
        || rest
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '+'))
}

/// The account row: `someone@example.com (Google AI Pro)`.
fn is_account(t: &str) -> bool {
    let t = beside_logo(t);
    let Some((who, plan)) = t.split_once(" (") else {
        return false;
    };
    plan.ends_with(')') && !who.contains(' ') && who.contains('@')
}

// ---------------------------------------------------------------- content

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum Sty {
    Plain,
    Bold,
    Code,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum LineKind {
    Para,
    /// A `•` item, with its nesting depth.
    Bullet(u8),
    /// A `1.` item: number and depth.
    Ordered(u32, u8),
    /// A row of a code block.
    Code,
}

/// A word: text runs with no space between them.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
struct Word(Vec<(String, Sty)>);

impl Word {
    fn plain(&self) -> String {
        self.0.iter().map(|(t, _)| t.as_str()).collect()
    }
}

/// Text as words with line starts in between, so a message can be cut and
/// joined at any word: the top block on screen often starts in the middle
/// of a line whose first rows scrolled off.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
enum Piece {
    /// Starts a line. `blank`: an empty row came before it.
    Line {
        kind: LineKind,
        blank: bool,
    },
    Word(Word),
    /// A code-block row, verbatim.
    Code(String),
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
enum Content {
    User(Vec<Piece>),
    Agent(Vec<Piece>),
    Notice(Vec<Piece>),
    Tool {
        name: String,
        args: String,
        status: ToolStatus,
        output: Vec<String>,
    },
    Gap,
    Divider,
}

impl Content {
    fn text(&self) -> Option<&[Piece]> {
        match self {
            Content::User(p) | Content::Agent(p) | Content::Notice(p) => Some(p),
            _ => None,
        }
    }

    fn with_text(&self, pieces: Vec<Piece>) -> Content {
        match self {
            Content::User(_) => Content::User(pieces),
            Content::Notice(_) => Content::Notice(pieces),
            _ => Content::Agent(pieces),
        }
    }

    fn same_kind(&self, other: &Content) -> bool {
        std::mem::discriminant(self) == std::mem::discriminant(other)
    }
}

fn hash_str(s: &str) -> u64 {
    let mut h = DefaultHasher::new();
    s.hash(&mut h);
    h.finish()
}

/// The words of a text (code rows count as one word each, spaces
/// collapsed), hashed, with the index of the piece each comes from.
fn keys(pieces: &[Piece]) -> (Vec<u64>, Vec<usize>) {
    let mut k = Vec::new();
    let mut at = Vec::new();
    for (i, p) in pieces.iter().enumerate() {
        match p {
            Piece::Word(w) => {
                k.push(hash_str(&w.plain()));
                at.push(i);
            }
            Piece::Code(c) => {
                k.push(hash_str(
                    &c.split_whitespace().collect::<Vec<_>>().join(" "),
                ));
                at.push(i);
            }
            Piece::Line { .. } => {}
        }
    }
    (k, at)
}

// ---------------------------------------------------------------- reading

/// A block of the transcript as the screen shows it now.
#[derive(Clone, Debug, PartialEq)]
struct Block {
    content: Content,
    /// Its start may have scrolled off the top of the screen.
    partial: bool,
    /// The question tool's `? ...` row, which has no dot to give its status.
    question: bool,
}

/// A block with its words, ready to be lined up.
struct Seen {
    block: Block,
    keys: Vec<u64>,
    pos: Vec<usize>,
}

impl Seen {
    fn new(block: Block) -> Seen {
        let (keys, pos) = block.content.text().map(keys).unwrap_or_default();
        Seen { block, keys, pos }
    }

    fn keyed(&self) -> Keyed<'_> {
        Keyed {
            c: &self.block.content,
            k: &self.keys,
            p: &self.pos,
        }
    }
}

fn bullet_marker(rest: &str) -> bool {
    ["• ", "◦ ", "▪ ", "‣ "].iter().any(|m| rest.starts_with(m))
}

/// `12. ` at the start: the number and the marker's length in cells.
fn ordered_marker(rest: &str) -> Option<(u32, usize)> {
    let digits = rest.chars().take_while(|c| c.is_ascii_digit()).count();
    if digits == 0 || digits > 3 || !rest[digits..].starts_with(". ") {
        return None;
    }
    Some((rest[..digits].parse().ok()?, digits + 2))
}

/// The row starts an item of its own: a list item or a `⎿` line.
fn starts_item(row: &Row) -> bool {
    let rest = row.rest();
    row.indent() == 0
        || bullet_marker(rest)
        || ordered_marker(rest).is_some()
        || rest.starts_with('⎿')
}

/// The words of `row` from cell `from` on.
fn words_of(row: &Row, from: usize, styled: bool) -> Vec<Word> {
    let mut words = Vec::new();
    let mut cur: Vec<(String, Sty)> = Vec::new();
    for cell in row.cells.iter().skip(from) {
        if cell.c == ' ' {
            if !cur.is_empty() {
                words.push(Word(std::mem::take(&mut cur)));
            }
            continue;
        }
        let sty = if !styled {
            Sty::Plain
        } else if cell.a.fg == Fg::BrightBlue {
            Sty::Code
        } else if cell.a.bold {
            Sty::Bold
        } else {
            Sty::Plain
        };
        match cur.last_mut() {
            Some((t, s)) if *s == sty => t.push(cell.c),
            _ => cur.push((cell.c.to_string(), sty)),
        }
    }
    if !cur.is_empty() {
        words.push(Word(cur));
    }
    words
}

/// `next` continues `prev` because agy wrapped it: the first word of `next`
/// would not have fitted on `prev`. `w` is agy's wrap width.
fn wraps(prev: &Row, next: &Row, w: usize) -> bool {
    prev.width() + 1 + next.first_word_width() > w
}

/// One logical line: row `i` from cell `from`, plus the rows agy wrapped it
/// onto (indent `cont` or `cont2`, not starting an item of their own, not
/// rejected by `stop`). Returns the words and the next row.
#[allow(clippy::too_many_arguments)]
fn read_line(
    rows: &[Row],
    i: usize,
    end: usize,
    w: usize,
    from: usize,
    cont: (usize, usize),
    styled: bool,
    stop: &dyn Fn(&Row) -> bool,
) -> (Vec<Word>, usize) {
    let mut words = words_of(&rows[i], from, styled);
    let mut j = i + 1;
    while j < end {
        let r = &rows[j];
        let indent = r.indent();
        if r.blank() || is_skipped(r) || (indent != cont.0 && indent != cont.1) || stop(r) {
            break;
        }
        let prev = &rows[j - 1];
        if !wraps(prev, r, w) {
            break;
        }
        let mut more = words_of(r, indent, styled);
        // A token longer than a row (a path, a URL) is cut at the edge, so
        // its pieces join without a space.
        if prev.width() >= w && prev.last_word_width() > w / 3 && !more.is_empty() {
            if let Some(last) = words.last_mut() {
                last.0.extend(more.remove(0).0);
            }
        }
        words.extend(more);
        j += 1;
    }
    (words, j)
}

fn push_line(pieces: &mut Vec<Piece>, kind: LineKind, blank: bool, words: Vec<Word>) {
    pieces.push(Piece::Line { kind, blank });
    pieces.extend(words.into_iter().map(Piece::Word));
}

/// Rows of plain text that belong together (a prompt, a notice): the first
/// from cell `from`, then rows at indent `cont` that `same` accepts, each
/// either wrapped onto the line before or a line of its own.
fn read_plain(
    rows: &[Row],
    i: usize,
    end: usize,
    w: usize,
    from: usize,
    cont: usize,
    same: &dyn Fn(&Row) -> bool,
) -> (Vec<Piece>, usize) {
    let stop = |r: &Row| !same(r);
    let mut pieces = Vec::new();
    let (words, mut j) = read_line(rows, i, end, w, from, (cont, cont), false, &stop);
    push_line(&mut pieces, LineKind::Para, false, words);
    while j < end {
        let r = &rows[j];
        if r.blank() || is_skipped(r) || r.indent() != cont || !same(r) {
            break;
        }
        let (words, next) = read_line(rows, j, end, w, cont, (cont, cont), false, &stop);
        push_line(&mut pieces, LineKind::Para, false, words);
        j = next;
    }
    (pieces, j)
}

/// `[Rejected] implementation_plan.md`: agy's own message in the prompt row.
fn is_bracket_notice(pieces: &[Piece]) -> bool {
    let first = pieces.iter().find_map(|p| match p {
        Piece::Word(w) => Some(w.plain()),
        _ => None,
    });
    first.is_some_and(|w| {
        w.len() > 2
            && w.starts_with('[')
            && w.ends_with(']')
            && w[1..w.len() - 1].chars().all(|c| c.is_alphabetic())
    })
}

fn read_user(rows: &[Row], i: usize, end: usize, w: usize, from: usize) -> (Content, usize) {
    // Wrapped rows keep the prompt's colour. agy draws a `⎿` result under
    // a slash command in that colour too, but it is a notice of its own.
    let attr = rows[i].first_attr();
    let same = move |r: &Row| r.first_attr() == attr && !starts_item(r);
    let (pieces, j) = read_plain(rows, i, end, w, from, 2, &same);
    if is_bracket_notice(&pieces) {
        (Content::Notice(pieces), j)
    } else {
        (Content::User(pieces), j)
    }
}

/// `● Name(args) (ctrl+o to expand)`, and rows agy drew right under it.
fn read_tool(rows: &[Row], i: usize, end: usize) -> (Content, usize) {
    let row = &rows[i];
    let marker = row.cells[0];
    let rest = row.text[marker.c.len_utf8()..].trim();
    let rest = rest
        .strip_suffix("(ctrl+o to expand)")
        .or_else(|| rest.strip_suffix("(ctrl+o to collapse)"))
        .unwrap_or(rest)
        .trim_end();
    let (name, args) = match rest.find('(') {
        Some(open) if rest.ends_with(')') => (
            rest[..open].trim().to_string(),
            rest[open + 1..rest.len() - 1].to_string(),
        ),
        _ => (rest.to_string(), String::new()),
    };
    let status = match (marker.c, marker.a.fg) {
        ('○', _) => ToolStatus::Running,
        (_, Fg::Yellow) => ToolStatus::Waiting,
        (_, Fg::Gray) => ToolStatus::Cancelled,
        (_, Fg::Red) => ToolStatus::Failed,
        _ => ToolStatus::Done,
    };
    let mut output = Vec::new();
    let mut j = i + 1;
    while j < end {
        let r = &rows[j];
        if r.blank() || r.indent() < 2 || r.rest().starts_with('⎿') || is_skipped(r) {
            break;
        }
        output.push(r.text.trim().to_string());
        j += 1;
    }
    (
        Content::Tool {
            name,
            args,
            status,
            output,
        },
        j,
    )
}

/// `? Which colour do you prefer?`: the question tool's record. The answer
/// follows as a `> ...` row. The row has no dot, so it reads as `done`;
/// [`ChatLog::observe`] makes it `waiting` while its card is open.
fn read_question(rows: &[Row], i: usize, end: usize, w: usize) -> (Content, usize) {
    let stop = |r: &Row| starts_item(r);
    let (words, j) = read_line(rows, i, end, w, 2, (2, 2), false, &stop);
    let args = words.iter().map(Word::plain).collect::<Vec<_>>().join(" ");
    (
        Content::Tool {
            name: "Question".into(),
            args,
            status: ToolStatus::Done,
            output: Vec::new(),
        },
        j,
    )
}

/// `  ⎿  text`, continued at the text's column.
fn read_marked_notice(rows: &[Row], i: usize, end: usize, w: usize) -> (Content, usize) {
    let row = &rows[i];
    let k = row.indent();
    let from = k + 1 + row.cells[k + 1..].iter().take_while(|c| c.c == ' ').count();
    let same = |r: &Row| !starts_item(r);
    let (pieces, j) = read_plain(rows, i, end, w, from, from, &same);
    (Content::Notice(pieces), j)
}

/// One line of agy's reply at row `i`.
fn read_agent_line(
    rows: &[Row],
    i: usize,
    end: usize,
    w: usize,
    blank: bool,
) -> (Vec<Piece>, usize) {
    let row = &rows[i];
    let k = row.indent();
    let rest = row.rest();
    let depth = (k.saturating_sub(2) / 2).min(u8::MAX as usize) as u8;
    let (kind, from, cont) = if bullet_marker(rest) {
        (LineKind::Bullet(depth), k + 2, (k, k + 2))
    } else if let Some((n, len)) = ordered_marker(rest) {
        (LineKind::Ordered(n, depth), k + len, (k, k + len))
    } else if k >= 4 {
        // A code block: agy draws it indented 4, without fences.
        let code: String = row.cells.iter().skip(4).map(|c| c.c).collect();
        return (
            vec![
                Piece::Line {
                    kind: LineKind::Code,
                    blank,
                },
                Piece::Code(code),
            ],
            i + 1,
        );
    } else {
        (LineKind::Para, k, (k, k))
    };
    let stop = |r: &Row| starts_item(r);
    let (words, j) = read_line(rows, i, end, w, from, cont, true, &stop);
    let mut pieces = Vec::new();
    push_line(&mut pieces, kind, blank, words);
    (pieces, j)
}

/// The blocks in rows `start..end`. `fresh`: the screen shows the start of
/// the conversation, so no block is cut off at the top.
fn read_blocks(rows: &[Row], start: usize, end: usize, fresh: bool, w: usize) -> Vec<Block> {
    let mut blocks: Vec<Block> = Vec::new();
    let mut agent: Option<Block> = None;
    let mut blank = false;
    let mut first = true;
    let mut i = start;
    let flush = |agent: &mut Option<Block>, blocks: &mut Vec<Block>| {
        if let Some(b) = agent.take() {
            blocks.push(b);
        }
    };
    while i < end {
        let row = &rows[i];
        if row.blank() {
            blank = true;
            i += 1;
            continue;
        }
        if is_skipped(row) {
            i += 1;
            continue;
        }
        let at_top = first && !fresh;
        first = false;
        let t = row.text.as_str();
        if is_rule(t, 20) {
            flush(&mut agent, &mut blocks);
            blank = false;
            i += 1;
            continue;
        }
        let k = row.indent();
        let rest = row.rest();
        let marker = |m: char| rest.starts_with(m) && rest[m.len_utf8()..].starts_with(' ');
        let mut question = false;
        let read = if k == 0 && (t == ">" || t.starts_with("> ")) {
            Some(read_user(rows, i, end, w, 2))
        } else if k == 0 && (marker('●') || marker('○')) {
            Some(read_tool(rows, i, end))
        } else if k == 0 && marker('?') {
            question = true;
            Some(read_question(rows, i, end, w))
        } else if k == 0 {
            let same = |r: &Row| r.indent() == 0 && !starts_item_col0(r);
            let (pieces, j) = read_plain(rows, i, end, w, 0, 0, &same);
            Some((Content::Notice(pieces), j))
        } else if rest.starts_with('⎿') {
            Some(read_marked_notice(rows, i, end, w))
        } else if at_top && row.first_attr().is_some_and(|a| a.is_user()) {
            // The rest of a prompt whose first rows scrolled off.
            let (c, j) = read_user(rows, i, end, w, k);
            blocks.push(Block {
                content: c,
                partial: true,
                question: false,
            });
            i = j;
            blank = false;
            continue;
        } else if at_top && row.first_attr().is_some_and(|a| a.fg == Fg::Gray) {
            let same = |r: &Row| !starts_item(r);
            let (pieces, j) = read_plain(rows, i, end, w, k, k, &same);
            blocks.push(Block {
                content: Content::Notice(pieces),
                partial: true,
                question: false,
            });
            i = j;
            blank = false;
            continue;
        } else {
            None
        };
        if let Some((content, j)) = read {
            flush(&mut agent, &mut blocks);
            blocks.push(Block {
                content,
                partial: false,
                question,
            });
            blank = false;
            i = j;
            continue;
        }
        // agy's reply.
        let line_blank = blank && agent.is_some();
        let (pieces, j) = read_agent_line(rows, i, end, w, line_blank);
        match &mut agent {
            Some(Block {
                content: Content::Agent(p),
                ..
            }) => p.extend(pieces),
            _ => {
                agent = Some(Block {
                    content: Content::Agent(pieces),
                    partial: at_top,
                    question: false,
                })
            }
        }
        blank = false;
        i = j;
    }
    flush(&mut agent, &mut blocks);
    blocks
}

/// With a card open, the newest tool row is the one the card asks about. A
/// question row has no dot to say so: when it is the last block, right
/// above the card, make it `waiting`. (An answered question has its answer,
/// a `> ...` row, after it.) Once the card is gone it reads as `done` again,
/// and the change goes out as an update.
fn question_waiting(blocks: &mut [Block]) {
    if let Some(Block {
        content: Content::Tool { status, .. },
        question: true,
        ..
    }) = blocks.last_mut()
    {
        *status = ToolStatus::Waiting;
    }
}

/// A column-0 row that starts something else (so an unknown column-0 text
/// does not swallow it).
fn starts_item_col0(row: &Row) -> bool {
    let t = row.text.as_str();
    t == ">"
        || ["> ", "● ", "○ ", "? "].iter().any(|m| t.starts_with(m))
        || is_rule(t, 20)
        || is_skipped(row)
}

// ---------------------------------------------------------------- markdown

/// Markdown punctuation that is escaped wherever it appears in plain text.
const ESCAPED: &[char] = &['\\', '`', '*', '_', '[', ']', '<', '>', '&', '~', '|'];

fn escape(t: &str) -> String {
    let mut out = String::with_capacity(t.len());
    for c in t.chars() {
        if ESCAPED.contains(&c) {
            out.push('\\');
        }
        out.push(c);
    }
    out
}

/// Escape what would start a block at the start of a line: `#`, `-`, `+`,
/// `=`, and `1.` / `1)`.
fn escape_line_start(line: String) -> String {
    if line.starts_with(['#', '-', '+', '=']) {
        return format!("\\{line}");
    }
    let digits = line.chars().take_while(|c| c.is_ascii_digit()).count();
    if digits > 0 && line[digits..].starts_with(['.', ')']) {
        return format!("{}\\{}", &line[..digits], &line[digits..]);
    }
    line
}

fn code_span(t: &str) -> String {
    let mut longest = 0;
    let mut run = 0;
    for c in t.chars() {
        run = if c == '`' { run + 1 } else { 0 };
        longest = longest.max(run);
    }
    let fence = "`".repeat(longest + 1);
    let pad = if t.starts_with('`') || t.ends_with('`') {
        " "
    } else {
        ""
    };
    format!("{fence}{pad}{t}{pad}{fence}")
}

/// Words as inline Markdown: `**bold**`, `` `code` ``, the rest escaped.
fn inline(words: &[&Word]) -> String {
    let mut segs: Vec<(String, Sty)> = Vec::new();
    let push = |segs: &mut Vec<(String, Sty)>, t: &str, s: Sty| match segs.last_mut() {
        Some((text, sty)) if *sty == s => text.push_str(t),
        _ => segs.push((t.to_string(), s)),
    };
    for (i, w) in words.iter().enumerate() {
        if i > 0 {
            let before = segs.last().map(|s| s.1);
            let after = w.0.first().map(|r| r.1);
            let s = if before == after {
                before.unwrap_or(Sty::Plain)
            } else {
                Sty::Plain
            };
            push(&mut segs, " ", s);
        }
        for (t, s) in &w.0 {
            push(&mut segs, t, *s);
        }
    }
    let mut out = String::new();
    for (t, s) in segs {
        match s {
            Sty::Plain => out.push_str(&escape(&t)),
            Sty::Bold => {
                let core = t.trim();
                if core.is_empty() {
                    out.push_str(&t);
                } else {
                    let lead = &t[..t.len() - t.trim_start().len()];
                    let trail = &t[t.trim_end().len()..];
                    out.push_str(lead);
                    out.push_str("**");
                    out.push_str(&escape(core));
                    out.push_str("**");
                    out.push_str(trail);
                }
            }
            Sty::Code => out.push_str(&code_span(&t)),
        }
    }
    out
}

struct MdLine<'a> {
    kind: LineKind,
    blank: bool,
    words: Vec<&'a Word>,
    code: Option<&'a str>,
}

fn md_lines(pieces: &[Piece]) -> Vec<MdLine<'_>> {
    let mut lines: Vec<MdLine> = Vec::new();
    for p in pieces {
        match p {
            Piece::Line { kind, blank } => lines.push(MdLine {
                kind: *kind,
                blank: *blank,
                words: Vec::new(),
                code: None,
            }),
            Piece::Word(w) => match lines.last_mut() {
                Some(l) => l.words.push(w),
                None => lines.push(MdLine {
                    kind: LineKind::Para,
                    blank: false,
                    words: vec![w],
                    code: None,
                }),
            },
            Piece::Code(c) => match lines.last_mut() {
                Some(l) if l.kind == LineKind::Code && l.code.is_none() => l.code = Some(c),
                _ => lines.push(MdLine {
                    kind: LineKind::Code,
                    blank: false,
                    words: Vec::new(),
                    code: Some(c),
                }),
            },
        }
    }
    lines
}

/// agy's reply as Markdown (the subset in PROTOCOL.md): paragraphs, `- ` and
/// `1. ` lists, fenced code blocks, `**bold**` and `` `code` ``. A newline
/// inside a paragraph or list item is a line break agy drew.
fn markdown(pieces: &[Piece]) -> String {
    let lines = md_lines(pieces);
    let mut out = String::new();
    // Content column of the open list items, by depth.
    let mut items: Vec<usize> = Vec::new();
    let mut prev: Option<LineKind> = None;
    let mut i = 0;
    while i < lines.len() {
        let l = &lines[i];
        if l.kind == LineKind::Code {
            let mut code: Vec<(bool, &str)> = Vec::new();
            while i < lines.len() && lines[i].kind == LineKind::Code {
                let blank = lines[i].blank && !code.is_empty();
                code.push((blank, lines[i].code.unwrap_or("")));
                i += 1;
            }
            let mut longest = 2;
            for (_, c) in &code {
                let mut run = 0;
                for ch in c.chars() {
                    run = if ch == '`' { run + 1 } else { 0 };
                    longest = longest.max(run);
                }
            }
            let fence = "`".repeat(longest + 1);
            if !out.is_empty() {
                out.push_str("\n\n");
            }
            out.push_str(&fence);
            out.push('\n');
            for (blank, c) in code {
                if blank {
                    out.push('\n');
                }
                out.push_str(c);
                out.push('\n');
            }
            out.push_str(&fence);
            prev = Some(LineKind::Code);
            items.clear();
            continue;
        }
        let text = escape_line_start(inline(&l.words));
        let in_list = matches!(prev, Some(LineKind::Bullet(_) | LineKind::Ordered(..)));
        match l.kind {
            LineKind::Para => {
                if prev.is_none() {
                } else if !l.blank && in_list {
                    // A line of its own inside the item above.
                    out.push('\n');
                    out.push_str(&" ".repeat(items.last().copied().unwrap_or(2)));
                    out.push_str(&text);
                    i += 1;
                    continue;
                } else if !l.blank && prev == Some(LineKind::Para) {
                    out.push('\n');
                } else {
                    out.push_str("\n\n");
                }
                items.clear();
                out.push_str(&text);
                prev = Some(LineKind::Para);
            }
            LineKind::Bullet(d) | LineKind::Ordered(_, d) => {
                let d = d as usize;
                if prev.is_none() {
                } else if in_list && !l.blank {
                    out.push('\n');
                } else {
                    out.push_str("\n\n");
                    items.clear();
                }
                let indent = if d == 0 {
                    0
                } else {
                    items.get(d - 1).copied().unwrap_or(2 * d)
                };
                let marker = match l.kind {
                    LineKind::Ordered(n, _) => format!("{n}. "),
                    _ => "- ".to_string(),
                };
                items.truncate(d);
                items.push(indent + marker.len());
                out.push_str(&" ".repeat(indent));
                out.push_str(&marker);
                out.push_str(&text);
                prev = Some(l.kind);
            }
            LineKind::Code => unreachable!("handled above"),
        }
        i += 1;
    }
    out
}

/// Plain text: words joined by spaces, lines by newlines.
fn plain(pieces: &[Piece]) -> String {
    let mut out = String::new();
    let mut line_start = true;
    for p in pieces {
        match p {
            Piece::Line { .. } => {
                if !out.is_empty() {
                    out.push('\n');
                }
                line_start = true;
            }
            Piece::Word(w) => {
                if !line_start {
                    out.push(' ');
                }
                out.push_str(&w.plain());
                line_start = false;
            }
            Piece::Code(c) => {
                out.push_str(c);
                line_start = false;
            }
        }
    }
    out
}

fn body(content: &Content) -> ChatBody {
    match content {
        Content::User(p) => ChatBody::User { text: plain(p) },
        Content::Agent(p) => ChatBody::Agent { text: markdown(p) },
        Content::Notice(p) => ChatBody::Notice { text: plain(p) },
        Content::Tool {
            name,
            args,
            status,
            output,
        } => ChatBody::Tool {
            name: name.clone(),
            args: args.clone(),
            status: *status,
            output: output.clone(),
        },
        Content::Gap => ChatBody::Gap,
        Content::Divider => ChatBody::Divider,
    }
}

// ---------------------------------------------------------------- matching

/// `Create(/a/b...c/d.txt)` against `Create(/a/b/x...d.txt)`: agy elides the
/// middle of long arguments, differently at each width.
fn args_compatible(a: &str, b: &str) -> bool {
    if a == b {
        return true;
    }
    let fits = |full: &str, head: &str, tail: &str| {
        full.len() >= head.len() + tail.len() && full.starts_with(head) && full.ends_with(tail)
    };
    match (a.split_once("..."), b.split_once("...")) {
        (None, None) => false,
        (Some((h, t)), None) => fits(b, h, t),
        (None, Some((h, t))) => fits(a, h, t),
        (Some((h1, t1)), Some((h2, t2))) => {
            (h1.starts_with(h2) || h2.starts_with(h1)) && (t1.ends_with(t2) || t2.ends_with(t1))
        }
    }
}

/// A message or block with its words (see [`keys`]).
#[derive(Clone, Copy)]
struct Keyed<'a> {
    c: &'a Content,
    k: &'a [u64],
    p: &'a [usize],
}

/// A complete block on screen is the known message `e`: the same prompt,
/// tool or notice; for a reply, one that starts the same way (it may have
/// grown, or agy redrew its end).
fn same_message(e: Keyed, v: Keyed) -> bool {
    match (e.c, v.c) {
        (
            Content::Tool {
                name: n1, args: a1, ..
            },
            Content::Tool {
                name: n2, args: a2, ..
            },
        ) => n1 == n2 && args_compatible(a1, a2),
        (Content::Agent(_), Content::Agent(_)) => {
            let common = e.k.iter().zip(v.k).take_while(|(x, y)| x == y).count();
            let shorter = e.k.len().min(v.k.len());
            e.k == v.k || (common > 0 && common * 2 >= shorter)
        }
        (Content::User(_), Content::User(_)) | (Content::Notice(_), Content::Notice(_)) => {
            e.k == v.k
        }
        _ => false,
    }
}

/// The longest `k` such that the last `k` of `a` are the first `k` of `b`.
fn overlap(a: &[u64], b: &[u64]) -> usize {
    let max = a.len().min(b.len());
    (1..=max)
        .rev()
        .find(|&k| a[a.len() - k..] == b[..k])
        .unwrap_or(0)
}

/// The top block on screen, `v`, may be the end of the known message `e`.
/// Returns `e` with what `v` adds, or `None` if `v` is not part of `e`.
fn merge_partial(e: Keyed, v: Keyed) -> Option<Content> {
    if let (Content::Tool { .. }, Content::Tool { .. }) = (e.c, v.c) {
        return same_message(e, v).then(|| v.c.clone());
    }
    let (et, vt) = (e.c.text()?, v.c.text()?);
    let (ek, vk) = (e.k, v.k);
    if vk.is_empty() {
        return Some(e.c.clone());
    }
    // Nothing new: the screen shows the end of `e`.
    if ek.ends_with(vk) {
        return Some(e.c.clone());
    }
    // The block on screen may have been read as another kind (its first
    // rows are gone); only an exact end of `e` counts then.
    if !e.c.same_kind(v.c) {
        return None;
    }
    // `v` continues `e`.
    let k = overlap(ek, vk);
    if k > 0 && k >= vk.len().min(ek.len()).min(3) {
        let mut pieces = et.to_vec();
        pieces.extend_from_slice(&vt[v.p[k - 1] + 1..]);
        return Some(e.c.with_text(pieces));
    }
    // agy redrew the end of `e`: `v` starts inside it. `v` replaces what
    // follows; `e`'s pieces before that point stay, its line start too.
    let m = vk.len().min(8);
    if ek.len() >= m && (m >= 2 || vk.len() == 1) {
        let lo = ek.len().saturating_sub(4096);
        let found = (lo..=ek.len().saturating_sub(m))
            .rev()
            .find(|&s| ek[s..s + m] == vk[..m]);
        if let Some(s) = found {
            let mut pieces = et[..e.p[s]].to_vec();
            pieces.extend_from_slice(&vt[v.p[0]..]);
            return Some(e.c.with_text(pieces));
        }
    }
    None
}

// ---------------------------------------------------------------- the log

struct Entry {
    id: u64,
    content: Content,
    keys: Vec<u64>,
    pos: Vec<usize>,
    trimmed: bool,
    msg: ChatMessage,
    size: usize,
}

impl Entry {
    fn new(id: u64, content: Content) -> Entry {
        let mut e = Entry {
            id,
            content,
            keys: Vec::new(),
            pos: Vec::new(),
            trimmed: false,
            msg: ChatMessage {
                id,
                body: ChatBody::Gap,
                trimmed: false,
            },
            size: 0,
        };
        e.render();
        e
    }

    fn keyed(&self) -> Keyed<'_> {
        Keyed {
            c: &self.content,
            k: &self.keys,
            p: &self.pos,
        }
    }

    fn render(&mut self) {
        (self.keys, self.pos) = self.content.text().map(keys).unwrap_or_default();
        self.msg = ChatMessage {
            id: self.id,
            body: body(&self.content),
            trimmed: self.trimmed,
        };
        self.size = self.msg.text_len();
    }

    /// Drop the start of a message over [`MAX_MESSAGE_TEXT`], whole lines
    /// first, down to nine tenths of the limit (so a growing reply is not
    /// cut again at every frame).
    fn trim_head(&mut self) {
        let target = MAX_MESSAGE_TEXT * 9 / 10;
        match &mut self.content {
            Content::Tool { output, .. } => {
                let mut size: usize = output.iter().map(|l| l.len() + 1).sum();
                while size > target && !output.is_empty() {
                    size -= output[0].len() + 1;
                    output.remove(0);
                }
            }
            Content::User(p) | Content::Agent(p) | Content::Notice(p) => {
                let piece_len = |p: &Piece| match p {
                    Piece::Line { .. } => 1,
                    Piece::Word(w) => w.0.iter().map(|(t, _)| t.len()).sum::<usize>() + 1,
                    Piece::Code(c) => c.len() + 1,
                };
                let mut size: usize = p.iter().map(piece_len).sum();
                // Whole lines, keeping the last one.
                let starts: Vec<usize> = p
                    .iter()
                    .enumerate()
                    .filter(|(_, x)| matches!(x, Piece::Line { .. }))
                    .map(|(i, _)| i)
                    .collect();
                let mut cut = 0;
                for &next in starts.iter().filter(|&&s| s > 0) {
                    if size <= target {
                        break;
                    }
                    size -= p[cut..next].iter().map(piece_len).sum::<usize>();
                    cut = next;
                }
                p.drain(..cut);
                // Then words of that line.
                while size > target {
                    let Some(at) = p.iter().position(|x| !matches!(x, Piece::Line { .. })) else {
                        break;
                    };
                    size -= piece_len(&p[at]);
                    p.remove(at);
                }
            }
            _ => return,
        }
        self.trimmed = true;
        self.render();
    }
}

/// Changes to the chat, for the wire.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ChatOp {
    Append(Vec<ChatMessage>),
    Update(ChatMessage),
}

impl ChatOp {
    pub fn into_msg(self, session_id: &str) -> LocalMsg {
        match self {
            ChatOp::Append(messages) => LocalMsg::ChatAppend {
                session_id: session_id.to_string(),
                messages,
            },
            ChatOp::Update(message) => LocalMsg::ChatUpdate {
                session_id: session_id.to_string(),
                message,
            },
        }
    }
}

#[derive(Default)]
struct Changes {
    appended: Vec<u64>,
    updated: Vec<u64>,
}

/// The chat of one session, built from its frames. See the module docs.
pub struct ChatLog {
    entries: VecDeque<Entry>,
    next_id: u64,
    total: usize,
    trimmed: bool,
    /// Header rows seen (logo excepted), to recognise them once the title
    /// has scrolled off.
    header: Vec<String>,
    /// The logo's rows, from a header that had the title or account row.
    logo: Vec<String>,
    last_fingerprint: Option<u64>,
    /// The last frame did not line up and was set aside: look again, and
    /// put in a gap (or divider) if it still does not.
    retry: bool,
}

impl Default for ChatLog {
    fn default() -> Self {
        ChatLog::new()
    }
}

impl ChatLog {
    pub fn new() -> ChatLog {
        ChatLog {
            entries: VecDeque::new(),
            next_id: 1,
            total: 0,
            trimmed: false,
            header: Vec::new(),
            logo: Vec::new(),
            last_fingerprint: None,
            retry: false,
        }
    }

    pub fn messages(&self) -> Vec<ChatMessage> {
        self.entries.iter().map(|e| e.msg.clone()).collect()
    }

    /// Older messages were dropped to stay under the limits.
    pub fn trimmed(&self) -> bool {
        self.trimmed
    }

    /// The last frame was set aside; observe again even if nothing changed.
    pub fn wants_retry(&self) -> bool {
        self.retry
    }

    /// The whole chat as `chat_snapshot` parts.
    pub fn snapshot(&self, session_id: &str) -> Vec<LocalMsg> {
        snapshot_parts(
            session_id,
            self.entries.iter().map(|e| &e.msg),
            self.trimmed,
        )
    }

    /// Read a frame (the emulator's styled rows, `cols` wide). `settled`:
    /// agy has been quiet for a moment, so the frame is not half drawn; a
    /// gap or divider needs a settled frame, or two frames in a row that do
    /// not line up.
    pub fn observe(&mut self, lines: &[Vec<Run>], cols: u16, settled: bool) -> Vec<ChatOp> {
        let cols = cols as usize;
        let colors = Colors::new();
        let rows = rows_from(lines, &colors);
        let texts: Vec<String> = rows.iter().map(|r| r.text.clone()).collect();
        let Some((end, card)) = region_end(&rows, &texts, cols) else {
            return Vec::new();
        };
        let (start, fresh) = self.skip_header(&rows, end);
        let fingerprint = {
            let mut h = DefaultHasher::new();
            // A card closing can leave the transcript rows as they were; the
            // question row's status still changes.
            (fresh, cols, card).hash(&mut h);
            for r in &rows[start..end] {
                r.text.hash(&mut h);
                for c in &r.cells {
                    c.a.hash(&mut h);
                }
            }
            h.finish()
        };
        if self.last_fingerprint == Some(fingerprint) && !self.retry {
            return Vec::new();
        }
        self.last_fingerprint = Some(fingerprint);
        let w = cols.saturating_sub(3).max(8);
        let mut blocks = read_blocks(&rows, start, end, fresh, w);
        if card {
            question_waiting(&mut blocks);
        }
        let mut ch = Changes::default();
        self.apply(blocks, fresh, settled, &mut ch);
        if !card {
            self.settle_questions(&mut ch);
        }
        self.enforce_limits(&mut ch);
        self.ops(ch)
    }

    fn known_header(&self, t: &str) -> bool {
        let t = beside_logo(t);
        if t.is_empty() {
            return false;
        }
        self.header.iter().any(|m| {
            m == t
                || (t.len() >= 12 && m.starts_with(t))
                || (m.len() >= 12 && t.starts_with(m.as_str()))
        })
    }

    /// A logo row seen in a header before.
    fn known_logo(&self, t: &str) -> bool {
        is_logo(t) && self.logo.iter().any(|l| l == t.trim())
    }

    /// Skip agy's header at the top of the transcript, and learn its rows.
    /// Returns where the transcript starts and whether the header was there
    /// (then the screen shows the conversation from its start).
    fn skip_header(&mut self, rows: &[Row], end: usize) -> (usize, bool) {
        let Some(first) = (0..end).find(|&i| !rows[i].blank()) else {
            return (end, false);
        };
        let mut i = first;
        let mut learned: Vec<String> = Vec::new();
        let mut logo: Vec<String> = Vec::new();
        let mut saw = false;
        // Logo rows alone do not make a header (agy may draw block
        // characters itself): the title, the account row or a remembered
        // row must be there too.
        let mut sure = false;
        // Every run so far was rows of the remembered logo.
        let mut known_logo = true;
        while i < end {
            let Some(s) = (i..end).find(|&r| !rows[r].blank()) else {
                i = end;
                break;
            };
            // A run of header rows ends at an empty row, and never takes in
            // the rule or prompt that start the transcript.
            let stops = |r: usize| {
                let t = rows[r].text.as_str();
                rows[r].blank() || is_rule(t, 20) || t == ">" || t.starts_with("> ")
            };
            if stops(s) {
                i = s;
                break;
            }
            let run_end = (s..end).find(|&r| stops(r)).unwrap_or(end);
            let texts: Vec<&str> = rows[s..run_end].iter().map(|r| r.text.as_str()).collect();
            // The title or account row makes the rest of its run header
            // (model, folder); rows above it must be logo or known.
            let header = match texts.iter().position(|t| is_title(t) || is_account(t)) {
                Some(a) => {
                    let ok = texts[..a]
                        .iter()
                        .all(|t| is_logo(t) || self.known_header(t));
                    if ok {
                        learned.extend(texts[a..].iter().map(|t| beside_logo(t).to_string()));
                        sure = true;
                    }
                    ok
                }
                None => {
                    sure |= texts.iter().any(|t| !is_logo(t) && self.known_header(t));
                    texts.iter().all(|t| is_logo(t) || self.known_header(t))
                }
            };
            if !header {
                i = s;
                break;
            }
            known_logo &= texts.iter().all(|t| self.known_logo(t));
            logo.extend(
                texts
                    .iter()
                    .filter(|t| is_logo(t))
                    .map(|t| t.trim().to_string()),
            );
            saw = true;
            i = run_end;
        }
        // Only the logo's last rows, with nothing under them: a list under
        // the input box pushed the rest of an empty conversation's header
        // off the screen.
        let rest_blank = (i..end).all(|r| rows[r].blank());
        if saw && !sure && known_logo && rest_blank {
            return (i, true);
        }
        if !saw || !sure {
            return (first, false);
        }
        // The transcript after the header starts with a prompt.
        if let Some(n) = (i..end).find(|&r| !rows[r].blank()) {
            let t = rows[n].text.as_str();
            if !(is_rule(t, 20) || t == ">" || t.starts_with("> ")) {
                return (first, false);
            }
        }
        for t in learned {
            if !t.is_empty() && !self.header.contains(&t) && self.header.len() < HEADER_MEMORY {
                self.header.push(t);
            }
        }
        for t in logo {
            if !self.logo.contains(&t) && self.logo.len() < HEADER_MEMORY {
                self.logo.push(t);
            }
        }
        (i, true)
    }

    fn index_of(&self, id: u64) -> Option<usize> {
        self.entries.binary_search_by_key(&id, |e| e.id).ok()
    }

    fn push(&mut self, content: Content, ch: &mut Changes) {
        let id = self.next_id;
        self.next_id += 1;
        let e = Entry::new(id, content);
        self.total += e.size;
        self.entries.push_back(e);
        ch.appended.push(id);
    }

    fn update(&mut self, idx: usize, content: Content, ch: &mut Changes) {
        let e = &mut self.entries[idx];
        if e.content == content {
            return;
        }
        self.total -= e.size;
        e.content = content;
        e.trimmed = false;
        e.render();
        self.total += e.size;
        ch.updated.push(e.id);
    }

    /// No card is open, so no question waits for an answer: a question row
    /// still `waiting` (its row left the screen with its card) is `done`.
    fn settle_questions(&mut self, ch: &mut Changes) {
        for idx in 0..self.entries.len() {
            if let Content::Tool {
                name,
                args,
                status: ToolStatus::Waiting,
                output,
            } = &self.entries[idx].content
            {
                if name == "Question" {
                    let done = Content::Tool {
                        name: name.clone(),
                        args: args.clone(),
                        status: ToolStatus::Done,
                        output: output.clone(),
                    };
                    self.update(idx, done, ch);
                }
            }
        }
    }

    /// A frame that does not line up: act on it only when settled or when
    /// the frame before did not line up either.
    fn confirm(&mut self, settled: bool) -> bool {
        if settled || self.retry {
            self.retry = false;
            true
        } else {
            self.retry = true;
            false
        }
    }

    /// Where the current conversation starts: after the last divider, past
    /// any gaps.
    fn conversation_start(&self) -> usize {
        let mut i = self
            .entries
            .iter()
            .rposition(|e| e.content == Content::Divider)
            .map_or(0, |d| d + 1);
        while i < self.entries.len() && self.entries[i].content == Content::Gap {
            i += 1;
        }
        i
    }

    fn apply(&mut self, blocks: Vec<Block>, fresh: bool, settled: bool, ch: &mut Changes) {
        let seen: Vec<Seen> = blocks.into_iter().map(Seen::new).collect();
        let n = self.entries.len();
        if fresh {
            let start = self.conversation_start();
            if seen.is_empty() {
                // An empty conversation where there was one: `/clear`.
                if start < n {
                    if self.confirm(settled) {
                        self.push(Content::Divider, ch);
                    }
                } else {
                    self.retry = false;
                }
                return;
            }
            if start >= n {
                self.retry = false;
                for s in seen {
                    self.push(s.block.content, ch);
                }
                return;
            }
            if same_message(self.entries[start].keyed(), seen[0].keyed()) {
                self.retry = false;
                self.merge(start, seen, ch);
                return;
            }
            if self.confirm(settled) {
                self.push(Content::Divider, ch);
                for s in seen {
                    self.push(s.block.content, ch);
                }
            }
            return;
        }
        if seen.is_empty() {
            self.retry = false;
            return;
        }
        match self.find_anchor(&seen) {
            Some(j) => {
                self.retry = false;
                self.merge(j, seen, ch);
            }
            None => {
                if self.confirm(settled) {
                    if !self.entries.is_empty() {
                        self.push(Content::Gap, ch);
                    }
                    for s in seen {
                        self.push(s.block.content, ch);
                    }
                }
            }
        }
    }

    /// The known message the top block on screen belongs to: the one after
    /// which the most blocks line up, the newest of those.
    fn find_anchor(&self, seen: &[Seen]) -> Option<usize> {
        let n = self.entries.len();
        let mut best: Option<(usize, usize)> = None;
        for j in (n.saturating_sub(ANCHOR_WINDOW)..n).rev() {
            let e = self.entries[j].keyed();
            let fits = if seen[0].block.partial {
                merge_partial(e, seen[0].keyed()).is_some()
            } else {
                same_message(e, seen[0].keyed())
            };
            if !fits {
                continue;
            }
            let score = 1 + self.follow(j + 1, &seen[1..]);
            if best.is_none_or(|(s, _)| score > s) {
                best = Some((score, j));
            }
            if score == seen.len() {
                break;
            }
        }
        best.map(|(_, j)| j)
    }

    /// The known message for block `v`, at or after `p`, passing over at
    /// most [`SKIP_LIMIT`] messages that left the screen. A reply in the
    /// place of the newest message, itself a reply, is that reply: agy
    /// streams Markdown raw and draws it again once it is complete
    /// (`[a](file:///...)` becomes `a`), so the words can change a lot.
    fn next_match(&self, p: usize, v: &Seen) -> Option<usize> {
        let n = self.entries.len();
        if let Some(q) = (p..n.min(p + SKIP_LIMIT + 1))
            .find(|&q| same_message(self.entries[q].keyed(), v.keyed()))
        {
            return Some(q);
        }
        let reply = |c: &Content| matches!(c, Content::Agent(_));
        (p + 1 == n && reply(&self.entries[p].content) && reply(&v.block.content)).then_some(p)
    }

    /// How many of `seen` line up, in order, with messages from `p` on.
    fn follow(&self, mut p: usize, seen: &[Seen]) -> usize {
        let mut count = 0;
        for s in seen {
            match self.next_match(p, s) {
                Some(q) => {
                    count += 1;
                    p = q + 1;
                }
                None => break,
            }
        }
        count
    }

    /// The top block belongs to message `j`: update it and the messages
    /// after it, and append the rest.
    fn merge(&mut self, j: usize, seen: Vec<Seen>, ch: &mut Changes) {
        let mut seen = seen.into_iter();
        let first = seen.next().expect("a block");
        let content = if first.block.partial {
            merge_partial(self.entries[j].keyed(), first.keyed())
                .unwrap_or_else(|| self.entries[j].content.clone())
        } else {
            first.block.content
        };
        self.update(j, content, ch);
        let mut p = j + 1;
        while let Some(s) = seen.next() {
            match self.next_match(p, &s) {
                Some(q) => {
                    self.update(q, s.block.content, ch);
                    p = q + 1;
                }
                None => {
                    self.push(s.block.content, ch);
                    for s in seen.by_ref() {
                        self.push(s.block.content, ch);
                    }
                }
            }
        }
    }

    fn enforce_limits(&mut self, ch: &mut Changes) {
        for id in ch.appended.iter().chain(&ch.updated) {
            if let Some(i) = self.index_of(*id) {
                let e = &mut self.entries[i];
                if e.size > MAX_MESSAGE_TEXT {
                    self.total -= e.size;
                    e.trim_head();
                    self.total += e.size;
                }
            }
        }
        while self.entries.len() > MAX_MESSAGES || (self.total > MAX_TEXT && self.entries.len() > 1)
        {
            let e = self.entries.pop_front().expect("an entry");
            self.total -= e.size;
            self.trimmed = true;
        }
    }

    fn ops(&self, ch: Changes) -> Vec<ChatOp> {
        let mut out = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for id in &ch.updated {
            if ch.appended.contains(id) || !seen.insert(*id) {
                continue;
            }
            if let Some(i) = self.index_of(*id) {
                out.push(ChatOp::Update(self.entries[i].msg.clone()));
            }
        }
        let appended: Vec<ChatMessage> = ch
            .appended
            .iter()
            .filter_map(|id| self.index_of(*id).map(|i| self.entries[i].msg.clone()))
            .collect();
        if !appended.is_empty() {
            out.push(ChatOp::Append(appended));
        }
        out
    }
}

/// A chat as `chat_snapshot` messages: one part, or more when the text
/// would not fit in [`SNAPSHOT_PART_TEXT`].
pub fn snapshot_parts<'a>(
    session_id: &str,
    messages: impl IntoIterator<Item = &'a ChatMessage>,
    trimmed: bool,
) -> Vec<LocalMsg> {
    let mut parts: Vec<Vec<ChatMessage>> = vec![Vec::new()];
    let mut size = 0;
    for m in messages {
        let len = m.text_len();
        let part = parts.last().expect("a part");
        if !part.is_empty()
            && (size + len > SNAPSHOT_PART_TEXT || part.len() >= SNAPSHOT_PART_MESSAGES)
        {
            parts.push(Vec::new());
            size = 0;
        }
        parts.last_mut().expect("a part").push(m.clone());
        size += len;
    }
    let n = parts.len();
    parts
        .into_iter()
        .enumerate()
        .map(|(i, messages)| LocalMsg::ChatSnapshot {
            session_id: session_id.to_string(),
            part: i as u32,
            more: i + 1 < n,
            trimmed,
            messages,
        })
        .collect()
}

/// The daemon's copy of a session's chat, kept from the wrapper's
/// messages, for the snapshots phones get when they subscribe.
#[derive(Default)]
pub struct ChatMirror {
    messages: VecDeque<ChatMessage>,
    total: usize,
    trimmed: bool,
}

impl ChatMirror {
    /// Apply `chat_snapshot`, `chat_append` or `chat_update`, and return
    /// what changed, to pass on to phones: the snapshot part as it came,
    /// the appended messages that were new (ids only grow), the update of a
    /// message it holds. `None` when nothing changed, or for any other
    /// message.
    pub fn apply(&mut self, msg: &LocalMsg) -> Option<LocalMsg> {
        let out = match msg {
            LocalMsg::ChatSnapshot {
                part,
                trimmed,
                messages,
                ..
            } => {
                if *part == 0 {
                    self.messages.clear();
                    self.total = 0;
                    self.trimmed = *trimmed;
                }
                for m in messages {
                    self.push(m.clone());
                }
                Some(msg.clone())
            }
            LocalMsg::ChatAppend {
                session_id,
                messages,
            } => {
                let new: Vec<ChatMessage> = messages
                    .iter()
                    .filter(|m| self.push((*m).clone()))
                    .cloned()
                    .collect();
                (!new.is_empty()).then(|| LocalMsg::ChatAppend {
                    session_id: session_id.clone(),
                    messages: new,
                })
            }
            LocalMsg::ChatUpdate { message, .. } => {
                match self.messages.binary_search_by_key(&message.id, |m| m.id) {
                    Ok(i) if self.messages[i] != *message => {
                        self.total -= self.messages[i].text_len();
                        self.total += message.text_len();
                        self.messages[i] = message.clone();
                        Some(msg.clone())
                    }
                    _ => None,
                }
            }
            _ => return None,
        };
        while self.messages.len() > MAX_MESSAGES
            || (self.total > MAX_TEXT && self.messages.len() > 1)
        {
            let m = self.messages.pop_front().expect("a message");
            self.total -= m.text_len();
            self.trimmed = true;
        }
        out
    }

    /// Add a message unless it is not newer than the last one (ids only
    /// grow). Returns whether it was added.
    fn push(&mut self, m: ChatMessage) -> bool {
        if self.messages.back().is_some_and(|last| last.id >= m.id) {
            return false;
        }
        self.total += m.text_len();
        self.messages.push_back(m);
        true
    }

    pub fn messages(&self) -> impl Iterator<Item = &ChatMessage> {
        self.messages.iter()
    }

    pub fn snapshot(&self, session_id: &str) -> Vec<LocalMsg> {
        snapshot_parts(session_id, self.messages.iter(), self.trimmed)
    }
}

/// A readable rendering of a chat, for test transcripts and `phone_sim`.
pub fn transcript(messages: &[ChatMessage]) -> String {
    let mut out = String::new();
    for m in messages {
        let trimmed = if m.trimmed { " (trimmed)" } else { "" };
        match &m.body {
            ChatBody::User { text } => {
                out.push_str(&format!("=== #{} user{trimmed}\n{text}\n\n", m.id))
            }
            ChatBody::Agent { text } => {
                out.push_str(&format!("=== #{} agent{trimmed}\n{text}\n\n", m.id))
            }
            ChatBody::Notice { text } => {
                out.push_str(&format!("=== #{} notice{trimmed}\n{text}\n\n", m.id))
            }
            ChatBody::Tool {
                name,
                args,
                status,
                output,
            } => {
                let status = serde_json::to_value(status).expect("serialises");
                out.push_str(&format!(
                    "=== #{} tool {name}({args}) {}{trimmed}\n",
                    m.id,
                    status.as_str().unwrap_or("")
                ));
                for l in output {
                    out.push_str(&format!("| {l}\n"));
                }
                out.push('\n');
            }
            ChatBody::Gap => out.push_str(&format!("=== #{} gap\n\n", m.id)),
            ChatBody::Divider => out.push_str(&format!("=== #{} divider\n\n", m.id)),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::emulator::Emulator;

    /// The prompt's blue bold, bold, inline code, grey, reset.
    const U: &str = "\x1b[1;34m";
    const B: &str = "\x1b[1m";
    const C: &str = "\x1b[94m";
    const G: &str = "\x1b[90m";
    const N: &str = "\x1b[0m";

    const HEADER: &[&str] = &[
        "",
        "      ▄▀▀▄",
        "  ▄▀▀      ▀▀▄",
        "",
        "  \x1b[1;94mAntigravity CLI 1.5.20\x1b[0m",
        "  someone@example.com (Google AI Pro)",
        "  \x1b[90mGemini 4 Neon (XHigh)\x1b[0m",
        "  \x1b[90m/Volumes/work/blog\x1b[0m",
        "",
    ];

    /// Rows as agy draws them in a terminal `cols` wide: `body` from the
    /// top, then the idle input box and footer at the bottom of 40 rows.
    fn screen(cols: usize, body: &[String]) -> Vec<Vec<Run>> {
        let rule = "─".repeat(cols);
        let mut s = String::from("\x1b[H\x1b[2J");
        for (i, row) in body.iter().take(36).enumerate() {
            s.push_str(&format!("\x1b[{};1H{row}{N}", i + 1));
        }
        s.push_str(&format!(
            "\x1b[37;1H{G}{rule}{N}\x1b[38;1H\x1b[94m>{N}\x1b[39;1H{G}{rule}{N}\x1b[40;1H{G}? for shortcuts{N}"
        ));
        let mut e = Emulator::new(cols as u16, 40, false);
        e.feed(s.as_bytes());
        e.screen_lines()
    }

    fn rows(lines: &[&str]) -> Vec<String> {
        lines.iter().map(|s| s.to_string()).collect()
    }

    /// `text` word-wrapped like agy: rows at most `cols - 3` wide, the first
    /// after `first`, the others after two spaces. `style` wraps each row.
    fn wrapped(text: &str, cols: usize, first: &str, style: &str) -> Vec<String> {
        let w = cols - 3;
        let mut out = Vec::new();
        let mut row = String::new();
        let mut prefix = first.to_string();
        for word in text.split(' ') {
            let len = prefix.chars().count() + row.chars().count();
            if !row.is_empty() && len + 1 + word.chars().count() > w {
                out.push(format!("{style}{prefix}{row}{N}"));
                row.clear();
                prefix = "  ".into();
            }
            if !row.is_empty() {
                row.push(' ');
            }
            row.push_str(word);
        }
        out.push(format!("{style}{prefix}{row}{N}"));
        out
    }

    fn prompt(text: &str, cols: usize) -> Vec<String> {
        let mut v = vec![format!("{G}{}{N}", "─".repeat(60.min(cols)))];
        v.extend(wrapped(text, cols, "> ", U));
        v.push(String::new());
        v
    }

    fn with_header(body: Vec<String>) -> Vec<String> {
        let mut v = rows(HEADER);
        v.extend(body);
        v
    }

    fn look(log: &mut ChatLog, cols: usize, body: Vec<String>) -> Vec<ChatOp> {
        log.observe(&screen(cols, &body), cols as u16, true)
    }

    fn texts(log: &ChatLog) -> Vec<String> {
        log.messages()
            .iter()
            .map(|m| match &m.body {
                ChatBody::User { text } => format!("user: {text}"),
                ChatBody::Agent { text } => format!("agent: {text}"),
                ChatBody::Notice { text } => format!("notice: {text}"),
                ChatBody::Tool {
                    name,
                    args,
                    status,
                    output,
                } => format!("tool: {name}({args}) {status:?} {output:?}"),
                ChatBody::Gap => "gap".into(),
                ChatBody::Divider => "divider".into(),
            })
            .collect()
    }

    fn ids(log: &ChatLog) -> Vec<u64> {
        log.messages().iter().map(|m| m.id).collect()
    }

    /// 40 rows as agy draws them, from the top, without the idle box.
    fn raw_screen(cols: usize, rows: &[String]) -> Vec<Vec<Run>> {
        let mut s = String::from("\x1b[H\x1b[2J");
        for (i, row) in rows.iter().take(40).enumerate() {
            s.push_str(&format!("\x1b[{};1H{row}{N}", i + 1));
        }
        let mut e = Emulator::new(cols as u16, 40, false);
        e.feed(s.as_bytes());
        e.screen_lines()
    }

    /// `above` (the transcript's last rows), the empty input box pushed to
    /// the top, then a panel down to the last row: a quota panel like
    /// `/usage`, or (`picker`) a list like the `/model` picker.
    fn panel_screen(above: &[&str], picker: bool) -> Vec<String> {
        let rule = format!("{G}{}{N}", "─".repeat(120));
        let status = format!("{}{G}auto · Model · high", " ".repeat(100));
        let mut v: Vec<String> = above.iter().map(|s| s.to_string()).collect();
        v.extend([rule.clone(), "\x1b[94m>".into(), rule]);
        let (body, foot): (&[&str], &[&str]) = if picker {
            (
                &[
                    "\x1b[1mSwitch Model",
                    "",
                    "> Model One  (current)",
                    "  Model Two",
                ],
                &["Keyboard: ↑/↓ Navigate  enter Select  esc Go Back", ""],
            )
        } else {
            (
                &[
                    "\x1b[1m└ Models & Quota",
                    "",
                    "  Account: user1@example.com",
                    "",
                    "  Weekly Limit Remaining",
                    "    [██████░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░] 12.00%",
                ],
                &[
                    "  (1–20 of 30 lines)",
                    "  ↑/↓ Scroll · pgup/pgdown Page · ctrl+end Bottom · ctrl+home Top · esc Close",
                ],
            )
        };
        v.extend(body.iter().map(|s| s.to_string()));
        while v.len() < 39 - foot.len() {
            v.push(String::new());
        }
        v.extend(foot.iter().map(|s| s.to_string()));
        v.push(status);
        v
    }

    #[test]
    fn a_panel_over_the_transcript_changes_nothing() {
        let mut log = ChatLog::new();
        let mut body = prompt("list it", 120);
        body.extend(rows(&[
            "\x1b[32m●\x1b[0m Bash(ls)",
            "  a.txt",
            "  b.txt",
            "",
            "  Two files.",
            "",
            "    code row",
        ]));
        look(&mut log, 120, with_header(body.clone()));
        let before = log.messages();
        assert_eq!(
            texts(&log),
            [
                "user: list it",
                "tool: Bash(ls) Done [\"a.txt\", \"b.txt\"]",
                "agent: Two files.\n\n```\ncode row\n```"
            ]
        );
        // A tall panel leaves a row or two of the transcript above the box,
        // cut anywhere (here a tool's output row, which lines up with
        // nothing), settled frame after settled frame: no gap, no divider,
        // no new message.
        for picker in [false, true] {
            for above in [&["  b.txt", ""][..], &["    code row", ""], &["", ""], &[]] {
                let screen = raw_screen(120, &panel_screen(above, picker));
                let ops = log.observe(&screen, 120, true);
                assert!(ops.is_empty(), "{above:?}: {ops:?}");
            }
        }
        // It closes: the transcript is back, the chat carries on.
        look(&mut log, 120, with_header(body.clone()));
        assert_eq!(log.messages(), before);
        body.extend(prompt("next", 120));
        body.push("  Sure.".into());
        let ops = look(&mut log, 120, with_header(body));
        assert!(
            matches!(&ops[..], [ChatOp::Append(m)] if m.len() == 2),
            "{ops:?}"
        );
        assert_eq!(texts(&log)[3..], ["user: next", "agent: Sure."]);
    }

    /// agy 1.5.20 draws the logo beside the title, account, model and
    /// folder rows when they fit.
    const BESIDE: &[&str] = &[
        "",
        "      ▄▀▀▄        \x1b[1;94mAntigravity CLI 1.5.20\x1b[0m",
        "     ▀▀▀▀▀▀       someone@example.com (Google AI Pro)",
        "    ▀▀▀▀▀▀▀▀      \x1b[90mGemini 4 Neon (XHigh)\x1b[0m",
        "   ▄▀▀    ▀▀▄     \x1b[90m/tmp/project\x1b[0m",
        "  ▄▀▀      ▀▀▄",
        "",
    ];

    #[test]
    fn the_header_beside_the_logo_never_reaches_the_chat() {
        let mut log = ChatLog::new();
        look(&mut log, 120, rows(BESIDE));
        assert!(log.messages().is_empty(), "{:?}", texts(&log));
        let mut body = rows(BESIDE);
        body.extend(prompt("hi", 120));
        body.push("  Hello.".into());
        look(&mut log, 120, body);
        assert_eq!(texts(&log), ["user: hi", "agent: Hello."]);
        // Scrolled: the folder and logo rows on top are still header.
        let mut log = ChatLog::new();
        let mut first = rows(BESIDE);
        first.extend(prompt("hi", 120));
        look(&mut log, 120, first);
        let mut body = rows(&BESIDE[4..]);
        body.extend(prompt("hi", 120));
        body.push("  Hello.".into());
        look(&mut log, 120, body);
        assert_eq!(texts(&log), ["user: hi", "agent: Hello."]);
        assert!(!transcript(&log.messages()).contains("example.com"));
    }

    #[test]
    fn the_dropdown_pushing_the_box_up_adds_nothing() {
        let rule = format!("{G}{}{N}", "─".repeat(120));
        let mut log = ChatLog::new();
        look(&mut log, 120, rows(BESIDE));
        // The `/` dropdown with a long entry pushes the box to the top: only
        // the logo's last row is left above it, and agy's footer fell off.
        let mut v = rows(&["  ▄▀▀      ▀▀▄", "", &rule, "> /", &rule, "   ↑ 9 more"]);
        while v.len() < 37 {
            v.push("  a long description that wraps".into());
        }
        v.extend(
            [
                "   ↓ 3 more",
                "",
                "  ↑/↓ Navigate · enter Select · tab Complete",
            ]
            .map(String::from),
        );
        let ops = log.observe(&raw_screen(120, &v), 120, true);
        assert!(ops.is_empty(), "{ops:?}");
        // Without the list, only the logo's last row above the box: an empty
        // conversation whose header was pushed up.
        let mut v = rows(&["  ▄▀▀      ▀▀▄", "", &rule, "> /he", &rule]);
        v.resize(39, String::new());
        v.push(format!("{}{G}auto · Model · high", " ".repeat(100)));
        let ops = log.observe(&raw_screen(120, &v), 120, true);
        assert!(ops.is_empty(), "{ops:?}");
        // Back to the whole header: still no divider.
        look(&mut log, 120, rows(BESIDE));
        assert!(log.messages().is_empty(), "{:?}", texts(&log));

        // In a conversation, the row left above the box is cut anywhere: a
        // tool's output row lines up with nothing.
        let mut body = rows(BESIDE);
        body.extend(prompt("list it", 120));
        body.extend(rows(&["\x1b[32m●\x1b[0m Bash(ls)", "  a.txt", "  b.txt"]));
        look(&mut log, 120, body.clone());
        let before = log.messages();
        let mut v = rows(&["  b.txt", "", &rule, "> /", &rule, "   ↑ 9 more"]);
        while v.len() < 37 {
            v.push("  a long description that wraps".into());
        }
        v.extend(
            [
                "   ↓ 3 more",
                "",
                "  ↑/↓ Navigate · enter Select · tab Complete",
            ]
            .map(String::from),
        );
        let ops = log.observe(&raw_screen(120, &v), 120, true);
        assert!(ops.is_empty(), "{ops:?}");
        look(&mut log, 120, body);
        assert_eq!(log.messages(), before);
    }

    #[test]
    fn the_header_never_reaches_the_chat() {
        let mut log = ChatLog::new();
        let mut body = prompt("hi", 120);
        body.push("  Hello there.".into());
        look(&mut log, 120, with_header(body));
        assert_eq!(texts(&log), ["user: hi", "agent: Hello there."]);
        // Only the header: nothing yet.
        let mut log = ChatLog::new();
        look(&mut log, 120, rows(HEADER));
        assert!(log.messages().is_empty());
    }

    #[test]
    fn the_account_email_row_is_header_wherever_the_header_was_cut() {
        let email = "someone@example.com";
        // The screen scrolled: the account row is the top row, the title
        // is gone. A log that never saw the header still knows the row.
        let mut log = ChatLog::new();
        let mut body = rows(&HEADER[5..]);
        body.extend(prompt("hi", 120));
        body.push("  Hello.".into());
        look(&mut log, 120, body.clone());
        assert_eq!(texts(&log), ["user: hi", "agent: Hello."]);
        assert!(!transcript(&log.messages()).contains(email));

        // Once seen, the model and folder rows are known too, even with
        // the account row gone.
        let mut log = ChatLog::new();
        let mut first = prompt("hi", 120);
        first.push("  Hello.".into());
        look(&mut log, 120, with_header(first));
        let mut body = rows(&HEADER[6..]);
        body.extend(prompt("hi", 120));
        body.push("  Hello.".into());
        body.push("  More.".into());
        look(&mut log, 120, body);
        assert_eq!(texts(&log), ["user: hi", "agent: Hello.\nMore."]);
        let all = transcript(&log.messages());
        assert!(!all.contains(email) && !all.contains("Gemini") && !all.contains("/Volumes"));
    }

    #[test]
    fn block_characters_alone_are_not_the_header() {
        // A reply that draws a bar of block characters, scrolled to the top
        // of the screen above the next prompt: not a fresh conversation.
        let mut log = ChatLog::new();
        let mut body = prompt("draw a bar", 120);
        body.push("  Here:".into());
        body.push(String::new());
        body.push("  ▀▀▀▀▀▀▀▀▀▀".into());
        look(&mut log, 120, with_header(body));
        let mut later = rows(&["  ▀▀▀▀▀▀▀▀▀▀", ""]);
        later.extend(prompt("thanks", 120));
        look(&mut log, 120, later);
        assert_eq!(
            texts(&log),
            [
                "user: draw a bar",
                "agent: Here:\n\n▀▀▀▀▀▀▀▀▀▀",
                "user: thanks"
            ]
        );
    }

    #[test]
    fn wrapped_rows_join_and_line_breaks_stay() {
        let mut log = ChatLog::new();
        let long = "agy wraps a long paragraph at three columns short of the edge and continues it two columns in";
        let mut body = prompt("q", 40);
        body.extend(wrapped(long, 40, "  ", ""));
        assert!(body.len() > 5, "the paragraph wrapped: {body:?}");
        // Short rows that agy did not wrap: line breaks of their own.
        body.extend(rows(&["  one", "  two"]));
        look(&mut log, 40, with_header(body));
        assert_eq!(texts(&log)[1], format!("agent: {long}\none\ntwo"));
        // The prompt too.
        let mut log = ChatLog::new();
        look(&mut log, 40, with_header(prompt(long, 40)));
        assert_eq!(texts(&log), [format!("user: {long}")]);
    }

    #[test]
    fn lists_code_and_spans_become_markdown() {
        let mut log = ChatLog::new();
        let mut body = prompt("q", 60);
        let item =
            "Terminal emulators, which connect a graphical window to the master side of the pair.";
        let bullet = wrapped(item, 60, "  • ", "");
        assert_eq!(bullet.len(), 2, "{bullet:?}");
        body.extend(rows(&[
            &format!("  A {B}pseudo-terminal{N} ({B}PTY{N}) runs {C}ls -la{N}."),
            "",
            &bullet[0],
            &bullet[1],
            "  • SSH",
            "    ◦ nested",
            "",
            "  1. first",
            "  2. second",
            "",
            "    tty",
            "",
            "      indented",
            "",
            "  After.",
        ]));
        look(&mut log, 60, with_header(body));
        assert_eq!(
            texts(&log)[1],
            "agent: A **pseudo-terminal** (**PTY**) runs `ls -la`.\n\n\
             - Terminal emulators, which connect a graphical window to the master side of the pair.\n\
             - SSH\n  - nested\n\n\
             1. first\n2. second\n\n\
             ```\ntty\n\n  indented\n```\n\n\
             After."
        );
    }

    #[test]
    fn bold_across_a_wrap_is_one_span() {
        let mut log = ChatLog::new();
        let mut body = prompt("q", 40);
        body.extend(rows(&[
            &format!("  the child attaches through the {B}line{N}"),
            &format!("  {B}discipline{N}, which echoes."),
        ]));
        look(&mut log, 40, with_header(body));
        assert_eq!(
            texts(&log)[1],
            "agent: the child attaches through the **line discipline**, which echoes."
        );
    }

    #[test]
    fn plain_text_is_escaped_so_it_renders_as_drawn() {
        assert_eq!(
            escape("a*b_c `d` [e](f) <g> & ~h | \\"),
            "a\\*b\\_c \\`d\\` \\[e\\](f) \\<g\\> \\& \\~h \\| \\\\"
        );
        assert_eq!(
            escape_line_start("# not a heading".into()),
            "\\# not a heading"
        );
        assert_eq!(escape_line_start("- not a list".into()), "\\- not a list");
        assert_eq!(escape_line_start("2024. a year".into()), "2024\\. a year");
        assert_eq!(escape_line_start("56".into()), "56");
        assert_eq!(code_span("a`b"), "``a`b``");
        assert_eq!(code_span("`x"), "`` `x ``");

        let mut log = ChatLog::new();
        let mut body = prompt("use *stars* and # signs", 80);
        body.extend(rows(&["  2*3 = 6, see [docs]", "  # hash", "  - dash"]));
        look(&mut log, 80, with_header(body));
        // A prompt is plain text; a reply is Markdown with the text escaped.
        assert_eq!(
            texts(&log),
            [
                "user: use *stars* and # signs",
                "agent: 2\\*3 = 6, see \\[docs\\]\n\\# hash\n\\- dash"
            ]
        );
    }

    #[test]
    fn a_reply_scrolling_off_the_top_keeps_growing() {
        let mut log = ChatLog::new();
        let numbers = |r: std::ops::RangeInclusive<u32>| -> Vec<String> {
            r.map(|n| format!("  {n}")).collect()
        };
        let mut body = prompt("count", 120);
        body.extend(numbers(1..=10));
        look(&mut log, 120, with_header(body));
        assert_eq!(ids(&log), [1, 2]);
        // 25 rows later: the prompt and 1..=4 are gone, the top row may be
        // the end of anything. Nothing doubles, nothing is lost.
        let ops = look(&mut log, 120, numbers(5..=40));
        let want: Vec<String> = (1..=40).map(|n| n.to_string()).collect();
        assert_eq!(texts(&log)[1], format!("agent: {}", want.join("\n")));
        assert_eq!(ids(&log), [1, 2]);
        assert!(
            matches!(&ops[..], [ChatOp::Update(m)] if m.id == 2),
            "{ops:?}"
        );
        // The same screen again: no change.
        assert!(look(&mut log, 120, numbers(5..=40)).is_empty());
        // A paragraph cut at the top: the visible end is known.
        let long = "every PTY has two linked endpoints and the controlling application reads output from the master side";
        let mut log = ChatLog::new();
        let mut body = prompt("q", 40);
        body.extend(wrapped(long, 40, "  ", ""));
        look(&mut log, 40, with_header(body.clone()));
        let mut later: Vec<String> = body[body.len() - 2..].to_vec();
        later.extend(rows(&["", "  Next paragraph."]));
        look(&mut log, 40, later);
        assert_eq!(texts(&log)[1], format!("agent: {long}\n\nNext paragraph."));
    }

    #[test]
    fn a_streaming_reply_is_updated_in_place() {
        let mut log = ChatLog::new();
        let mut body = prompt("q", 120);
        body.push("  Created [hello.txt](file:///tmp/a".into());
        look(&mut log, 120, with_header(body.clone()));
        body.pop();
        body.push("  Created hello.txt containing hi.".into());
        let ops = look(&mut log, 120, with_header(body.clone()));
        assert_eq!(
            texts(&log),
            ["user: q", "agent: Created hello.txt containing hi."]
        );
        assert!(matches!(&ops[..], [ChatOp::Update(m)] if m.id == 2));
        // Growing, then a tool row after it.
        body.push("  More.".into());
        body.push(String::new());
        body.push("\x1b[32m●\x1b[0m \x1b[1;33mBash\x1b[0m(ls) (ctrl+o to expand)".into());
        look(&mut log, 120, with_header(body));
        assert_eq!(
            texts(&log),
            [
                "user: q",
                "agent: Created hello.txt containing hi.\nMore.",
                "tool: Bash(ls) Done []"
            ]
        );
        assert_eq!(ids(&log), [1, 2, 3]);
    }

    #[test]
    fn a_jump_gets_a_gap_instead_of_a_guess() {
        let numbers = |r: std::ops::RangeInclusive<u32>| -> Vec<String> {
            r.map(|n| format!("  {n}")).collect()
        };
        let mut log = ChatLog::new();
        let mut body = prompt("count", 120);
        body.extend(numbers(1..=10));
        look(&mut log, 120, with_header(body));
        // Rows 11..=59 went by unseen. A frame still being drawn is set
        // aside once...
        let later = numbers(60..=90);
        assert!(log.observe(&screen(120, &later), 120, false).is_empty());
        assert!(log.wants_retry());
        // ...and a gap goes in when the next look agrees.
        log.observe(&screen(120, &later), 120, false);
        assert!(!log.wants_retry());
        let t = texts(&log);
        assert_eq!(t.len(), 4, "{t:?}");
        assert_eq!(t[2], "gap");
        assert!(t[3].starts_with("agent: 60\n61"));
        // A glitch that lines up again on the next look leaves no gap.
        let mut log = ChatLog::new();
        let mut body = prompt("count", 120);
        body.extend(numbers(1..=10));
        look(&mut log, 120, with_header(body.clone()));
        log.observe(&screen(120, &numbers(60..=90)), 120, false);
        body.push("  11".into());
        log.observe(&screen(120, &with_header(body)), 120, false);
        assert_eq!(ids(&log), [1, 2]);
    }

    #[test]
    fn clear_starts_a_new_conversation_after_a_divider() {
        let mut log = ChatLog::new();
        let mut body = prompt("first", 120);
        body.push("  One.".into());
        look(&mut log, 120, with_header(body));
        // `/clear`: the header and an empty transcript.
        look(&mut log, 120, rows(HEADER));
        look(&mut log, 120, rows(HEADER));
        let mut body = prompt("second", 120);
        body.push("  Two.".into());
        look(&mut log, 120, with_header(body.clone()));
        look(&mut log, 120, with_header(body));
        assert_eq!(
            texts(&log),
            [
                "user: first",
                "agent: One.",
                "divider",
                "user: second",
                "agent: Two."
            ]
        );
        // A different conversation on a fresh screen, without the empty one
        // in between, also gets a divider.
        let mut body = prompt("third", 120);
        body.push("  Three.".into());
        look(&mut log, 120, with_header(body));
        assert_eq!(
            texts(&log)[5..],
            ["divider", "user: third", "agent: Three."]
        );
    }

    #[test]
    fn tool_rows_slash_commands_and_notices() {
        let mut log = ChatLog::new();
        let mut body = prompt("q", 120);
        body.extend(rows(&[
            "\x1b[32m●\x1b[0m \x1b[1;33mCreate\x1b[0m(/a/very/long...end/x.md) (ctrl+o to expand)",
            "",
            "\x1b[90m●\x1b[0m \x1b[1;33mBash\x1b[0m(echo bye) (ctrl+o to expand)",
            "",
            &format!("{G}  ⎿  Interrupted · What should Antigravity CLI do instead?{N}"),
            "",
            &format!("{U}> /artifact{N}"),
            &format!("{U}  ⎿  {N}Review submitted"),
            "",
            &format!("{G}{}{N}", "─".repeat(60)),
            &format!("{U}> [Rejected] plan.md{N}"),
            "",
            "\x1b[1;33m?\x1b[0m Which colour?",
            &format!("{U}> Teal{N}"),
        ]));
        look(&mut log, 120, with_header(body));
        assert_eq!(
            texts(&log),
            [
                "user: q",
                "tool: Create(/a/very/long...end/x.md) Done []",
                "tool: Bash(echo bye) Cancelled []",
                "notice: Interrupted · What should Antigravity CLI do instead?",
                "user: /artifact",
                "notice: Review submitted",
                "notice: [Rejected] plan.md",
                "tool: Question(Which colour?) Done []",
                "user: Teal",
            ]
        );
        assert!(args_compatible(
            "/a/very/long...end/x.md",
            "/a/very/long/path/to/the/end/x.md"
        ));
        assert!(args_compatible(
            "/a/very/long...end/x.md",
            "/a/very/lo...the/end/x.md"
        ));
        assert!(!args_compatible("/a/b...c.md", "/x/b/y/c.md"));
        assert!(!args_compatible("ls", "ls -la"));
    }

    #[test]
    fn spinner_tips_stats_and_status_rows_are_left_out() {
        let mut log = ChatLog::new();
        let mut body = prompt("q", 120);
        body.extend(rows(&[
            "  Checking first.",
            "",
            "4.8k in | 1.8k out | 1.3k thinking",
            "\x1b[33m○\x1b[0m \x1b[1;33mRead\x1b[0m(a.txt) (ctrl+o to expand)",
        ]));
        while body.len() < 33 {
            body.push(String::new());
        }
        body.push("⣻  Working...".into());
        body.push(format!(
            "└ Tip: Use /context to see files.{}1 artifact · /artifact to review",
            " ".repeat(40)
        ));
        body.push(format!(
            "{}1 artifact · /artifact to review",
            " ".repeat(88)
        ));
        look(&mut log, 120, with_header(body));
        assert_eq!(
            texts(&log),
            [
                "user: q",
                "agent: Checking first.",
                "tool: Read(a.txt) Running []"
            ]
        );
    }

    #[test]
    fn rows_of_an_open_card_are_left_out() {
        let rule = "─".repeat(120);
        let body = [
            &rows(HEADER)[..],
            &prompt("Run `echo hello`", 120),
            &rows(&["\x1b[33m●\x1b[0m \x1b[1;33mBash\x1b[0m(echo hello) (ctrl+o to expand)"]),
        ]
        .concat();
        let mut s = String::from("\x1b[H\x1b[2J");
        for (i, row) in body.iter().enumerate() {
            s.push_str(&format!("\x1b[{};1H{row}{N}", i + 1));
        }
        s.push_str(&format!(
            "\x1b[27;1HCommand\x1b[28;1H{rule}\x1b[30;1HRequesting permission for:\x1b[31;1H   echo hello\x1b[33;1HRun this command?\x1b[34;1H> 1. Yes, run command\x1b[35;1H  2. No, cancel\x1b[39;1H  ↑/↓ Navigate · tab Amend\x1b[40;1Hesc to cancel"
        ));
        let mut e = Emulator::new(120, 40, false);
        e.feed(s.as_bytes());
        let mut log = ChatLog::new();
        log.observe(&e.screen_lines(), 120, true);
        assert_eq!(
            texts(&log),
            [
                "user: Run `echo hello`",
                "tool: Bash(echo hello) Waiting []"
            ]
        );
    }

    #[test]
    fn a_tool_row_replaced_in_its_slot_is_kept() {
        // agy shows one tool row at a time while a turn runs.
        let tool = |dot: &str, name: &str| {
            format!("{dot}\x1b[0m \x1b[1;33m{name}\x1b[0m(x) (ctrl+o to expand)")
        };
        let mut log = ChatLog::new();
        let mut body = prompt("q", 120);
        body.push(tool("\x1b[33m○", "Bash"));
        look(&mut log, 120, with_header(body.clone()));
        body.pop();
        body.push(tool("\x1b[33m○", "Read"));
        look(&mut log, 120, with_header(body.clone()));
        body.pop();
        body.push(tool("\x1b[32m●", "Read"));
        body.push(String::new());
        body.push("  Done.".into());
        look(&mut log, 120, with_header(body));
        assert_eq!(
            texts(&log),
            [
                "user: q",
                "tool: Bash(x) Running []",
                "tool: Read(x) Done []",
                "agent: Done."
            ]
        );
    }

    #[test]
    fn a_resize_rewraps_without_doubling() {
        let long = "the same reply drawn again at another width wraps at other words but says the same thing";
        let mut log = ChatLog::new();
        let mut body = prompt(long, 100);
        body.extend(wrapped(long, 100, "  ", ""));
        look(&mut log, 100, with_header(body));
        let mut body = prompt(long, 50);
        body.extend(wrapped(long, 50, "  ", ""));
        let ops = look(&mut log, 50, with_header(body.clone()));
        assert!(ops.is_empty(), "{ops:?}");
        // Narrow enough that the prompt scrolls off: still the same.
        let ops = look(&mut log, 50, body[body.len() - 3..].to_vec());
        assert!(ops.is_empty(), "{ops:?}");
        assert_eq!(
            texts(&log),
            [format!("user: {long}"), format!("agent: {long}")]
        );
    }

    #[test]
    fn screens_without_the_main_ui_are_ignored() {
        let mut log = ChatLog::new();
        let mut e = Emulator::new(120, 40, false);
        e.feed("\x1b[1;1HAccessing workspace:\x1b[3;1H/tmp/x\x1b[5;1HDo you trust the contents of this project?\x1b[9;1H> Yes, I trust this folder\x1b[10;1H  No, exit\x1b[12;1H  ↑/↓ Navigate · enter Confirm".as_bytes());
        assert!(log.observe(&e.screen_lines(), 120, true).is_empty());
        let mut e = Emulator::new(120, 40, false);
        e.feed(b"\x1b[2;1HResume with -c (or command below):\x1b[3;1Hagy --conversation=x");
        assert!(log.observe(&e.screen_lines(), 120, true).is_empty());
        assert!(log.messages().is_empty());
    }

    #[test]
    fn the_session_limits_drop_the_oldest_messages() {
        let mut log = ChatLog::new();
        let mut ch = Changes::default();
        let word = |t: &str| Piece::Word(Word(vec![(t.to_string(), Sty::Plain)]));
        for n in 0..MAX_MESSAGES + 10 {
            log.push(
                Content::User(vec![
                    Piece::Line {
                        kind: LineKind::Para,
                        blank: false,
                    },
                    word(&n.to_string()),
                ]),
                &mut ch,
            );
        }
        log.enforce_limits(&mut ch);
        assert_eq!(log.entries.len(), MAX_MESSAGES);
        assert_eq!(log.messages()[0].id, 11);
        assert!(log.trimmed());
        assert!(log
            .snapshot("s")
            .iter()
            .all(|m| matches!(m, LocalMsg::ChatSnapshot { trimmed: true, .. })));

        // Text: 2 MiB per session.
        let mut log = ChatLog::new();
        let mut ch = Changes::default();
        let big = "x".repeat(100 << 10);
        for _ in 0..30 {
            log.push(Content::Notice(vec![word(&big)]), &mut ch);
        }
        log.enforce_limits(&mut ch);
        assert!(log.total <= MAX_TEXT);
        assert_eq!(
            log.total,
            log.messages().iter().map(|m| m.text_len()).sum::<usize>()
        );
        assert_eq!(log.entries.len(), MAX_TEXT / (100 << 10));

        // One message: its start goes, whole lines first.
        let mut log = ChatLog::new();
        let mut ch = Changes::default();
        let mut pieces = Vec::new();
        for n in 0..4000 {
            pieces.push(Piece::Line {
                kind: LineKind::Para,
                blank: false,
            });
            pieces.push(word(&format!("line{n}-{}", "y".repeat(90))));
        }
        log.push(Content::Agent(pieces), &mut ch);
        log.enforce_limits(&mut ch);
        let m = &log.messages()[0];
        assert!(m.trimmed);
        assert!(m.text_len() <= MAX_MESSAGE_TEXT, "{}", m.text_len());
        let ChatBody::Agent { text } = &m.body else {
            panic!()
        };
        assert!(text.ends_with(&format!("line3999-{}", "y".repeat(90))));
        assert!(!text.contains("line0-"));
    }

    #[test]
    fn snapshots_split_and_the_mirror_rebuilds_the_chat() {
        let msg = |id: u64, n: usize| ChatMessage {
            id,
            body: ChatBody::Agent {
                text: "z".repeat(n),
            },
            trimmed: false,
        };
        let all: Vec<ChatMessage> = (1..=5).map(|id| msg(id, 100 << 10)).collect();
        let parts = snapshot_parts("s", &all, false);
        assert_eq!(parts.len(), 3, "100 KiB messages, 256 KiB parts");
        for (i, p) in parts.iter().enumerate() {
            let LocalMsg::ChatSnapshot { part, more, .. } = p else {
                panic!()
            };
            assert_eq!((*part as usize, *more), (i, i < 2));
        }
        assert_eq!(
            snapshot_parts("s", &[], false).len(),
            1,
            "an empty chat is one part"
        );

        let mut mirror = ChatMirror::default();
        for p in &parts {
            assert_eq!(mirror.apply(p).as_ref(), Some(p));
        }
        assert_eq!(mirror.messages().cloned().collect::<Vec<_>>(), all);
        let update = LocalMsg::ChatUpdate {
            session_id: "s".into(),
            message: msg(3, 5),
        };
        assert_eq!(mirror.apply(&update).as_ref(), Some(&update));
        assert_eq!(mirror.apply(&update), None, "no change, nothing to pass on");
        let unknown = LocalMsg::ChatUpdate {
            session_id: "s".into(),
            message: msg(77, 5),
        };
        assert_eq!(mirror.apply(&unknown), None);
        // An append that repeats a message it has passes on only the new one.
        let passed = mirror.apply(&LocalMsg::ChatAppend {
            session_id: "s".into(),
            messages: vec![msg(5, 100 << 10), msg(6, 1)],
        });
        assert_eq!(
            passed,
            Some(LocalMsg::ChatAppend {
                session_id: "s".into(),
                messages: vec![msg(6, 1)],
            })
        );
        let got: Vec<u64> = mirror.messages().map(|m| m.text_len() as u64).collect();
        assert_eq!(got, [100 << 10, 100 << 10, 5, 100 << 10, 100 << 10, 1]);
        // A new snapshot replaces everything.
        mirror.apply(&snapshot_parts("s", &[msg(9, 2)], true)[0]);
        assert_eq!(mirror.messages().map(|m| m.id).collect::<Vec<_>>(), [9]);
        assert!(matches!(
            &mirror.snapshot("s")[0],
            LocalMsg::ChatSnapshot { trimmed: true, .. }
        ));
        assert_eq!(mirror.apply(&LocalMsg::Ok), None);
    }
}
