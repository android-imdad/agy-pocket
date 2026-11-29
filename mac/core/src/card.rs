//! Parse agy 1.5.x prompt cards off the rendered screen.
//!
//! A card looks like this (rows are 0-based, 120 columns):
//!
//! ```text
//! 26|Command                                   <- title
//! 27|────────────────────────────────────────  <- full-width rule
//! 29|Requesting permission for:                <- detail rows
//! 30|   echo hello
//! 32|Run this command?                         <- question
//! 33|> 1. Yes, run command                     <- options ("> " = highlight)
//! 36|  4. No, cancel
//! 38|  ↑/↓ Navigate · tab Amend · ...          <- hint row
//! 39|esc to cancel                             <- footer
//! ```
//!
//! The parser starts from the hint row and walks up, so it does not depend on
//! fixed row numbers (the question card scrolls up when Write-in opens).
//!
//! agy word-wraps long lines (an option label, the question, the command)
//! and continues them at column 0, so a continuation row looks like nothing
//! in particular (`settings.json)`). The parser therefore works on blocks of
//! non-blank rows: in the option block, a row that does not start the next
//! numbered option continues the one above it.

use crate::protocol::{Card, CardKind, CardOption};

/// A card as parsed from the screen, before it gets an id.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ParsedCard {
    pub kind: CardKind,
    pub title: String,
    pub question: String,
    /// The one line that says what the card is about: the command, the file
    /// path, the question, or the folder for the trust dialog.
    pub summary: Option<String>,
    pub detail: Vec<String>,
    pub options: Vec<CardOption>,
    pub write_in: bool,
    pub answer_open: bool,
    pub answer_text: Option<String>,
    /// Options are answered by digit (false for the trust dialog).
    pub numbered: bool,
}

impl ParsedCard {
    /// Identity of a card: what stays the same while the user moves the
    /// highlight or types into the write-in box.
    pub fn key(&self) -> String {
        let labels: Vec<&str> = self.options.iter().map(|o| o.label.as_str()).collect();
        format!(
            "{:?}\u{1}{}\u{1}{}\u{1}{}\u{1}{}",
            self.kind,
            self.title,
            self.question,
            self.detail.join("\n"),
            labels.join("\n")
        )
    }

    pub fn to_card(&self, id: &str) -> Card {
        Card {
            id: id.to_string(),
            kind: self.kind,
            title: self.title.clone(),
            question: self.question.clone(),
            summary: self.summary.clone(),
            detail: self.detail.clone(),
            options: self.options.clone(),
            write_in: self.write_in,
            answer_open: self.answer_open,
            answer_text: self.answer_text.clone(),
        }
    }

    pub fn highlighted(&self) -> Option<u32> {
        self.options.iter().find(|o| o.highlighted).map(|o| o.index)
    }
}

pub(crate) fn is_blank(s: &str) -> bool {
    s.trim().is_empty()
}

/// A rule row: only `─`, at least `min_len` of them.
pub(crate) fn is_rule(s: &str, min_len: usize) -> bool {
    let t = s.trim_end();
    !t.is_empty() && t.chars().all(|c| c == '─') && t.chars().count() >= min_len
}

/// `"> 1. label"` or `"  1. label"`.
fn parse_option(row: &str) -> Option<(bool, u32, String)> {
    let (hl, rest) = match row.strip_prefix("> ") {
        Some(r) => (true, r),
        None => (false, row.strip_prefix("  ")?),
    };
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    if digits.is_empty() || digits.len() > 2 {
        return None;
    }
    let after = rest[digits.len()..].strip_prefix(". ")?;
    let label = after.trim_end();
    if label.is_empty() {
        return None;
    }
    Some((hl, digits.parse().ok()?, label.to_string()))
}

/// Join word-wrapped prose (option labels, the question, typed answers).
/// agy breaks long lines at a space and continues at column 0, so the rows
/// join with one space.
fn join_prose(rows: &[&str]) -> String {
    let parts: Vec<&str> = rows
        .iter()
        .enumerate()
        .map(|(i, r)| if i == 0 { r.trim_end() } else { r.trim() })
        .collect();
    parts.join(" ")
}

/// Join a wrapped command or path. Like prose, except that a row that filled
/// the whole width was broken inside a long token (a path, a URL) and joins
/// without a space. A word-wrapped row that happens to end exactly at the
/// edge would lose its space, which only affects the summary text.
fn join_wrapped(rows: &[&str], cols: usize) -> String {
    let mut out = String::new();
    for (i, r) in rows.iter().enumerate() {
        if i == 0 {
            out.push_str(r.trim_end());
            continue;
        }
        if rows[i - 1].trim_end().chars().count() < cols {
            out.push(' ');
        }
        out.push_str(r.trim());
    }
    out
}

/// The contiguous non-blank rows ending at `end` (inclusive), as a range.
fn block_ending_at(rows: &[String], end: usize, limit: usize) -> std::ops::Range<usize> {
    let mut start = end;
    while start > 0 && end - (start - 1) < limit && !is_blank(&rows[start - 1]) {
        start -= 1;
    }
    start..end + 1
}

/// The nearest non-blank row at or above `from`, skipping blank rows.
fn last_non_blank_at_or_above(rows: &[String], from: usize, limit: usize) -> Option<usize> {
    (from.saturating_sub(limit)..=from)
        .rev()
        .find(|&i| !is_blank(&rows[i]))
}

/// A diff row in a file card: `  <line>  +  <text>` or `-`.
fn is_diff_row(row: &str) -> bool {
    let t = row.trim_start();
    let digits = t.chars().take_while(|c| c.is_ascii_digit()).count();
    digits > 0 && t[digits..].trim_start().starts_with(['+', '-'])
}

fn kind_for_title(title: &str) -> CardKind {
    match title {
        "Command" => CardKind::Command,
        "Question" => CardKind::Question,
        t if t.ends_with(" file") || t == "File" => CardKind::File,
        _ => CardKind::Approval,
    }
}

/// True for the hint row under a numbered card.
pub(crate) fn is_card_hint(row: &str) -> bool {
    row.starts_with("  ↑/↓ Navigate") || row.starts_with("  enter Submit")
}

/// Parse a numbered card whose hint row is `rows[hint]`.
///
/// Reading upward from the hint: blank rows, then optionally the write-in
/// box (`  Your answer:` and the typed text), then one block of non-blank
/// rows holding the question (unless a blank row separates it) and the
/// options. Inside that block every row that is not the next numbered option
/// continues the option above it, because agy wraps long labels to column 0.
pub fn parse_numbered(rows: &[String], hint: usize, cols: usize) -> Option<ParsedCard> {
    if hint == 0 || hint >= rows.len() {
        return None;
    }
    let mut end = last_non_blank_at_or_above(rows, hint - 1, 14)?;
    let mut block = block_ending_at(rows, end, 40);

    // The write-in box sits between the options and the hint.
    let (mut answer_open, mut answer_text) = (false, None);
    if rows[block.start].trim() == "Your answer:" {
        let typed: Vec<&str> = rows[block.start + 1..block.end]
            .iter()
            .map(|r| r.as_str())
            .collect();
        answer_open = true;
        answer_text = Some(if typed.is_empty() {
            String::new()
        } else {
            join_prose(&typed).trim().to_string()
        });
        end = last_non_blank_at_or_above(rows, block.start.checked_sub(1)?, 6)?;
        block = block_ending_at(rows, end, 40);
    }

    // Options: from the first "1." row to the end of the block. A row only
    // starts a new option if it carries the next number.
    let first = block
        .clone()
        .find(|&i| matches!(parse_option(&rows[i]), Some((_, 1, _))))?;
    let mut options: Vec<CardOption> = Vec::new();
    let mut pieces: Vec<Vec<String>> = Vec::new();
    for r in &rows[first..block.end] {
        match parse_option(r) {
            Some((hl, n, label)) if n as usize == options.len() + 1 => {
                options.push(CardOption {
                    index: n,
                    write_in: false,
                    label: String::new(),
                    highlighted: hl,
                });
                // Keep the full row so the width check sees where it wrapped.
                pieces.push(vec![label, r.clone()]);
            }
            _ => pieces.last_mut()?.push(r.clone()),
        }
    }
    for (o, p) in options.iter_mut().zip(&pieces) {
        // p[0] is the label from the first row, p[1] that row in full, then
        // the continuation rows.
        let mut rows_for_join: Vec<&str> = vec![p[1].as_str()];
        rows_for_join.extend(p[2..].iter().map(|s| s.as_str()));
        let joined = join_prose(&rows_for_join);
        let tail = joined[p[1].trim_end().len()..].to_string();
        o.label = format!("{}{}", p[0], tail);
        o.write_in = o.label.starts_with("Write-in");
    }

    // Question: the rows above the options in the same block, or else the
    // block above the blank row.
    // A rule inside the block is the title rule: the question starts below it.
    let after_rule = (block.start..first)
        .rev()
        .find(|&i| is_rule(&rows[i], 20))
        .map(|i| i + 1);
    let q_start = after_rule.unwrap_or(block.start);
    let question_rows: std::ops::Range<usize> = if first > q_start {
        q_start..first
    } else if after_rule.is_some() {
        return None;
    } else {
        let q_end = last_non_blank_at_or_above(rows, block.start.checked_sub(1)?, 6)?;
        block_ending_at(rows, q_end, 6)
    };
    if question_rows.clone().any(|i| is_rule(&rows[i], 20)) {
        return None;
    }
    let q_rows: Vec<&str> = rows[question_rows.clone()]
        .iter()
        .map(|r| r.as_str())
        .collect();
    let question = join_prose(&q_rows).trim().to_string();

    // Title: the row above the nearest full-width rule over the question.
    let min_rule = cols.saturating_sub(1).max(20);
    let q0 = question_rows.start;
    let rule = (q0.saturating_sub(30)..q0)
        .rev()
        .find(|&r| is_rule(&rows[r], min_rule));
    let (title, title_row, body) = match rule {
        Some(r) => {
            let t = (0..r).rev().find(|&t| !is_blank(&rows[t]));
            let title = t.map(|t| rows[t].trim().to_string()).unwrap_or_default();
            (title, t, r + 1..q0)
        }
        None => (String::new(), None, q0..q0),
    };
    let kind = kind_for_title(&title);
    let (detail, mut summary, path_clipped) = card_body(&rows[body.clone()], kind, cols);
    // agy clips a long path at the right edge, which cuts off the file name.
    // The tool line above the title (`● Create(<path>)`) elides the middle
    // instead, so it keeps the name: prefer it for a clipped path.
    if path_clipped {
        let tool = title_row.and_then(|t| {
            (t.saturating_sub(4)..t)
                .rev()
                .find(|&i| !is_blank(&rows[i]))
        });
        if let Some(arg) = tool.and_then(|i| tool_argument(&rows[i])) {
            summary = Some(arg);
        }
    }
    let summary = summary.or_else(|| (!question.is_empty()).then(|| question.clone()));
    let write_in = options.iter().any(|o| o.write_in);
    Some(ParsedCard {
        kind,
        title,
        question,
        summary,
        detail,
        options,
        write_in,
        answer_open,
        answer_text,
        numbered: true,
    })
}

/// The argument of a tool line: `● Create(<arg>) (ctrl+o to expand)`.
fn tool_argument(row: &str) -> Option<String> {
    let rest = row.trim().strip_prefix("● ")?;
    let rest = rest
        .trim_end()
        .strip_suffix("(ctrl+o to expand)")
        .unwrap_or(rest)
        .trim_end();
    let open = rest.find('(')?;
    let inner = rest[open + 1..].strip_suffix(')')?;
    (!inner.is_empty()).then(|| inner.to_string())
}

/// Detail rows and the summary line for the body between a card's title
/// rule and its question, and whether a file card's path was a single row
/// cut off at the right edge.
fn card_body(body: &[String], kind: CardKind, cols: usize) -> (Vec<String>, Option<String>, bool) {
    let mut detail: Vec<String> = Vec::new();
    let mut summary = None;
    let mut path_clipped = false;
    let mut i = 0;
    while i < body.len() {
        if is_blank(&body[i]) {
            i += 1;
            continue;
        }
        let row = body[i].trim_end();
        if kind == CardKind::Command && row.trim() == "Requesting permission for:" {
            // The command: the block under the label, joined across wraps.
            detail.push(row.to_string());
            let start = i + 1;
            let mut j = start;
            while j < body.len() && !is_blank(&body[j]) {
                j += 1;
            }
            if j > start {
                let parts: Vec<&str> = body[start..j].iter().map(|r| r.as_str()).collect();
                let command = join_wrapped(&parts, cols);
                summary = Some(command.trim().to_string());
                detail.push(command);
            }
            i = j;
            continue;
        }
        if kind == CardKind::File && summary.is_none() && !is_diff_row(row) {
            // The path: rows up to the first diff row or blank, joined.
            let start = i;
            let mut j = i;
            while j < body.len() && !is_blank(&body[j]) && !is_diff_row(&body[j]) {
                j += 1;
            }
            let parts: Vec<&str> = body[start..j].iter().map(|r| r.as_str()).collect();
            let path = join_wrapped(&parts, cols);
            path_clipped = parts.len() == 1 && parts[0].trim_end().chars().count() >= cols;
            summary = Some(path.trim().to_string());
            detail.push(path);
            i = j;
            continue;
        }
        detail.push(row.to_string());
        i += 1;
    }
    (detail, summary, path_clipped)
}

pub const TRUST_QUESTION: &str = "Do you trust the contents of this project?";

/// The workspace-trust dialog shown before the main UI.
pub fn parse_trust(rows: &[String]) -> Option<ParsedCard> {
    let q = rows.iter().position(|r| r.trim() == TRUST_QUESTION)?;
    let hint = rows[q..]
        .iter()
        .position(|r| r.starts_with("  ↑/↓ Navigate · enter Confirm"))?
        + q;
    let mut options = Vec::new();
    let mut detail: Vec<String> = Vec::new();
    for r in &rows[q + 1..hint] {
        if is_blank(r) {
            continue;
        }
        let (hl, label) = if let Some(l) = r.strip_prefix("> ") {
            (true, l)
        } else if let Some(l) = r.strip_prefix("  ") {
            (false, l)
        } else {
            detail.push(r.trim_end().to_string());
            continue;
        };
        options.push(CardOption {
            index: options.len() as u32 + 1,
            label: label.trim().to_string(),
            highlighted: hl,
            write_in: false,
        });
    }
    if options.is_empty() {
        return None;
    }
    // The folder path sits between "Accessing workspace:" and the question.
    let mut path_rows: Vec<String> = Vec::new();
    if let Some(a) = rows[..q]
        .iter()
        .position(|r| r.trim() == "Accessing workspace:")
    {
        path_rows = rows[a + 1..q]
            .iter()
            .filter(|r| !is_blank(r))
            .map(|r| r.trim().to_string())
            .collect();
    }
    let mut all_detail = Vec::new();
    let folder = (!path_rows.is_empty()).then(|| path_rows.concat());
    if let Some(f) = &folder {
        all_detail.push(f.clone());
    }
    all_detail.extend(detail);
    Some(ParsedCard {
        kind: CardKind::Trust,
        title: "Workspace trust".into(),
        question: TRUST_QUESTION.into(),
        summary: folder,
        detail: all_detail,
        options,
        write_in: false,
        answer_open: false,
        answer_text: None,
        numbered: false,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rows(lines: &[&str]) -> Vec<String> {
        lines.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn option_rows() {
        assert_eq!(
            parse_option("> 1. Yes, run command"),
            Some((true, 1, "Yes, run command".into()))
        );
        assert_eq!(
            parse_option("  4. No, cancel"),
            Some((false, 4, "No, cancel".into()))
        );
        assert_eq!(
            parse_option("  12. Twelve"),
            Some((false, 12, "Twelve".into()))
        );
        assert_eq!(parse_option("1. no indent"), None);
        assert_eq!(parse_option("  Your answer:"), None);
        assert_eq!(parse_option("> /artifact  View and review artifacts"), None);
    }

    #[test]
    fn wrapped_labels_join() {
        // agy wraps at a space and continues at column 0.
        let r = rows(&[
            "Title",
            &"─".repeat(40),
            "",
            "Do it?",
            "> 1. Yes, and always allow in this",
            "conversation for commands that start",
            "with 'echo'",
            "  2. No",
            "",
            "  ↑/↓ Navigate",
        ]);
        let c = parse_numbered(&r, 9, 40).unwrap();
        assert_eq!(
            c.options[0].label,
            "Yes, and always allow in this conversation for commands that start with 'echo'"
        );
        assert_eq!(c.options.len(), 2);
        assert_eq!(c.title, "Title");
        assert_eq!(c.question, "Do it?");
        assert_eq!(c.kind, CardKind::Approval);
    }

    #[test]
    fn coordinator_screen_with_a_wrapped_option() {
        // Rows 25-39 of a live 120-column screen (M1 emulator run).
        let r = rows(&[
            "Command",
            &"─".repeat(120),
            "",
            "Requesting permission for:",
            "   echo hello from the phone > hello.txt",
            "",
            "Run this command?",
            "> 1. Yes, run command",
            "  2. Yes, and always allow in this conversation for commands that start with 'echo hello from the phone > hello.txt'",
            "  3. Yes, and always allow for commands that start with 'echo hello from the phone > hello.txt' (Persist to",
            "settings.json)",
            "  4. No, cancel",
            "",
            "  ↑/↓ Navigate · tab Amend · ctrl+g edit/expand command",
        ]);
        let c = parse_numbered(&r, 13, 120).unwrap();
        assert_eq!(c.kind, CardKind::Command);
        assert_eq!(c.question, "Run this command?");
        assert_eq!(
            c.summary.as_deref(),
            Some("echo hello from the phone > hello.txt")
        );
        let labels: Vec<&str> = c.options.iter().map(|o| o.label.as_str()).collect();
        assert_eq!(
            labels,
            [
                "Yes, run command",
                "Yes, and always allow in this conversation for commands that start with 'echo hello from the phone > hello.txt'",
                "Yes, and always allow for commands that start with 'echo hello from the phone > hello.txt' (Persist to settings.json)",
                "No, cancel",
            ]
        );
        assert_eq!(c.highlighted(), Some(1));
    }

    #[test]
    fn join_rules() {
        assert_eq!(join_wrapped(&["ab cd", "ef"], 10), "ab cd ef");
        assert_eq!(join_prose(&["exactly ten", "more"]), "exactly ten more");
        // A row that filled the width was broken inside a word.
        assert_eq!(
            join_wrapped(&["/a/very/lo", "ng/path"], 10),
            "/a/very/long/path"
        );
        assert!(is_diff_row("  1  +  hi"));
        assert!(is_diff_row("  12 -  old"));
        assert!(!is_diff_row("/private/tmp/x"));
        assert_eq!(
            tool_argument("● Create(/a/b...c/d/hello.txt) (ctrl+o to expand)").as_deref(),
            Some("/a/b...c/d/hello.txt")
        );
        assert_eq!(tool_argument("● Bash(echo hi)").as_deref(), Some("echo hi"));
        assert_eq!(tool_argument("Command"), None);
    }

    #[test]
    fn needs_a_question() {
        let r = rows(&["  1. a", "  ↑/↓ Navigate"]);
        assert_eq!(parse_numbered(&r, 1, 40), None);
    }
}
