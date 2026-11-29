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

use crate::protocol::{Card, CardKind, CardOption};

/// A card as parsed from the screen, before it gets an id.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ParsedCard {
    pub kind: CardKind,
    pub title: String,
    pub question: String,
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

/// A wrapped option label continues on a row indented past the number.
fn is_continuation(row: &str) -> bool {
    row.starts_with("     ") && !is_blank(row)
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
pub fn parse_numbered(rows: &[String], hint: usize, cols: usize) -> Option<ParsedCard> {
    if hint == 0 || hint >= rows.len() {
        return None;
    }
    // Rows between the last option and the hint: blanks, or the write-in box.
    let mut last_opt = None;
    let mut i = hint;
    while i > 0 && hint - i < 14 {
        i -= 1;
        if parse_option(&rows[i]).is_some() {
            last_opt = Some(i);
            break;
        }
    }
    let last_opt = last_opt?;
    let between = &rows[last_opt + 1..hint];
    let answer_at = between.iter().position(|r| r.trim() == "Your answer:");
    // Only blanks may separate the options from the hint (or from the
    // write-in box). Anything else means the numbered rows above belong to
    // the transcript, for example under a slash-command menu.
    let gap = &between[..answer_at.unwrap_or(between.len())];
    if !gap.iter().all(|r| is_blank(r)) {
        return None;
    }
    let (answer_open, answer_text) = match answer_at {
        Some(p) => {
            let text: Vec<&str> = between[p + 1..]
                .iter()
                .map(|r| r.trim())
                .filter(|r| !r.is_empty())
                .collect();
            (true, Some(text.join("\n")))
        }
        None => (false, None),
    };

    // Walk up over option rows and wrapped-label rows.
    let mut top = last_opt;
    while top > 0 {
        let r = &rows[top - 1];
        if parse_option(r).is_some() || (is_continuation(r) && !is_blank(r)) {
            top -= 1;
        } else {
            break;
        }
    }
    let mut options: Vec<CardOption> = Vec::new();
    for r in &rows[top..=last_opt] {
        if let Some((hl, n, label)) = parse_option(r) {
            options.push(CardOption {
                index: n,
                write_in: label.starts_with("Write-in"),
                label,
                highlighted: hl,
            });
        } else if let Some(o) = options.last_mut() {
            o.label.push(' ');
            o.label.push_str(r.trim());
        } else {
            // A continuation row above the first option: not part of the list.
            continue;
        }
    }
    if options.is_empty() {
        return None;
    }

    // Question: the first non-blank row above the options.
    let mut q = top;
    loop {
        if q == 0 {
            return None;
        }
        q -= 1;
        if !is_blank(&rows[q]) {
            break;
        }
    }
    let question = rows[q].trim().to_string();
    if is_rule(&rows[q], 20) {
        return None;
    }

    // Title: the row above the nearest full-width rule.
    let min_rule = cols.saturating_sub(1).max(20);
    let mut title = String::new();
    let mut detail = Vec::new();
    let lowest = q.saturating_sub(30);
    let mut r = q;
    while r > lowest {
        r -= 1;
        if is_rule(&rows[r], min_rule) {
            if let Some(t) = (0..r).rev().find(|&t| !is_blank(&rows[t])) {
                title = rows[t].trim().to_string();
            }
            detail = rows[r + 1..q]
                .iter()
                .filter(|d| !is_blank(d))
                .map(|d| d.trim_end().to_string())
                .collect();
            break;
        }
    }
    let write_in = options.iter().any(|o| o.write_in);
    Some(ParsedCard {
        kind: kind_for_title(&title),
        title,
        question,
        detail,
        options,
        write_in,
        answer_open,
        answer_text,
        numbered: true,
    })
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
    if !path_rows.is_empty() {
        all_detail.push(path_rows.concat());
    }
    all_detail.extend(detail);
    Some(ParsedCard {
        kind: CardKind::Trust,
        title: "Workspace trust".into(),
        question: TRUST_QUESTION.into(),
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
        let r = rows(&[
            "Title",
            &"─".repeat(40),
            "Do it?",
            "> 1. Yes, and always allow in this conversation for commands",
            "     that start with 'echo'",
            "  2. No",
            "",
            "  ↑/↓ Navigate",
        ]);
        let c = parse_numbered(&r, 7, 40).unwrap();
        assert_eq!(
            c.options[0].label,
            "Yes, and always allow in this conversation for commands that start with 'echo'"
        );
        assert_eq!(c.options.len(), 2);
        assert_eq!(c.title, "Title");
        assert_eq!(c.kind, CardKind::Approval);
    }

    #[test]
    fn needs_a_question() {
        let r = rows(&["  1. a", "  ↑/↓ Navigate"]);
        assert_eq!(parse_numbered(&r, 1, 40), None);
    }
}
