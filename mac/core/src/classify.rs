//! Classify a settled agy screen into a session state (and card).
//!
//! Anchors, all searched from the bottom up (see docs/spike-agy-prompts.md):
//!
//! - input box: a `>` row between two full-width `─` rules;
//! - footer: the last non-empty row (`? for shortcuts`, `esc to cancel`,
//!   `press ctrl+c again to exit`);
//! - working: a braille spinner row (`⣻  Working...`) above the input box;
//! - card: a hint row (`  ↑/↓ Navigate ...` / `  enter Submit ...`) under
//!   numbered options, with footer `esc to cancel`;
//! - interrupted: `⎿  Interrupted` just above the input box.

use crate::card::{is_blank, is_card_hint, is_rule, parse_numbered, parse_trust, ParsedCard};
use crate::protocol::SessionState;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Classified {
    pub state: SessionState,
    pub card: Option<ParsedCard>,
}

impl Classified {
    fn state(state: SessionState) -> Self {
        Classified { state, card: None }
    }
}

pub(crate) fn is_spinner(row: &str) -> bool {
    let mut it = row.chars();
    matches!(it.next(), Some(c) if ('\u{2801}'..='\u{28ff}').contains(&c)) && it.next() == Some(' ')
}

/// The input box: `(top rule, bottom rule)`.
pub(crate) fn input_box(rows: &[String], cols: usize) -> Option<(usize, usize)> {
    let full = cols.saturating_sub(1).max(20);
    for top in (0..rows.len().saturating_sub(2)).rev() {
        if !is_rule(&rows[top], full) {
            continue;
        }
        let first = &rows[top + 1];
        if !(first == ">" || first.starts_with("> ")) {
            continue;
        }
        if let Some(bottom) = (top + 2..rows.len().min(top + 14)).find(|&b| is_rule(&rows[b], full))
        {
            return Some((top, bottom));
        }
    }
    None
}

pub fn classify(rows: &[String], cols: usize) -> Classified {
    let Some(footer_idx) = rows.iter().rposition(|r| !is_blank(r)) else {
        return Classified::state(SessionState::Starting);
    };
    let footer = rows[footer_idx].trim_start();

    if rows[footer_idx.saturating_sub(3)..=footer_idx]
        .iter()
        .any(|r| r.starts_with("Resume with -c"))
    {
        return Classified::state(SessionState::Unknown);
    }
    if let Some(card) = parse_trust(rows) {
        return Classified {
            state: SessionState::Card,
            card: Some(card),
        };
    }
    if footer.starts_with("press ctrl+c again to exit") {
        return Classified::state(SessionState::ExitPending);
    }
    if footer.starts_with("esc to cancel") {
        if let Some(h) = (footer_idx.saturating_sub(4)..footer_idx)
            .rev()
            .find(|&i| is_card_hint(&rows[i]))
        {
            if let Some(card) = parse_numbered(rows, h, cols) {
                return Classified {
                    state: SessionState::Card,
                    card: Some(card),
                };
            }
        }
    }

    let Some((top, bottom)) = input_box(rows, cols) else {
        // Splash and sign-in screens before the main UI, or something new.
        return Classified::state(SessionState::Unknown);
    };
    // A list under the box: the `/` dropdown. One taller than the screen
    // pushes agy's `esc to cancel` footer off the bottom.
    if rows[bottom + 1..].iter().any(|r| r.starts_with("  ↑/↓")) {
        return Classified::state(SessionState::Unknown);
    }
    let spinner = (top.saturating_sub(8)..top).any(|i| is_spinner(&rows[i]));
    if spinner {
        return Classified::state(SessionState::Working);
    }
    if footer.starts_with("esc to cancel") {
        // No spinner: a slash-command menu under the input box, or a frame
        // between two screens. Not "working", which would open a turn.
        return Classified::state(SessionState::Unknown);
    }
    // Interrupted: the last transcript rows above the box say so.
    let recent: Vec<&String> = rows[..top]
        .iter()
        .rev()
        .filter(|r| !is_blank(r))
        .take(2)
        .collect();
    if recent
        .iter()
        .any(|r| r.trim_start().starts_with("⎿  Interrupted"))
    {
        return Classified::state(SessionState::Interrupted);
    }
    Classified::state(SessionState::Idle)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn screen(body: &[&str], footer: &str) -> Vec<String> {
        let rule = "─".repeat(40);
        let mut v: Vec<String> = body.iter().map(|s| s.to_string()).collect();
        v.push(rule.clone());
        v.push(">".into());
        v.push(rule);
        v.push(footer.into());
        v
    }

    #[test]
    fn idle_working_interrupted() {
        assert_eq!(
            classify(&screen(&["hello"], "? for shortcuts"), 40).state,
            SessionState::Idle
        );
        assert_eq!(
            classify(&screen(&["⣻  Working...", "└ Tip: x"], "esc to cancel"), 40).state,
            SessionState::Working
        );
        assert_eq!(
            classify(
                &screen(
                    &["  ⎿  Interrupted · What should Antigravity CLI do instead?"],
                    "? for shortcuts"
                ),
                40
            )
            .state,
            SessionState::Interrupted
        );
        assert_eq!(
            classify(&screen(&[], "press ctrl+c again to exit"), 40).state,
            SessionState::ExitPending
        );
        assert_eq!(classify(&[], 40).state, SessionState::Starting);
        assert_eq!(
            classify(&["".into(), " ".into()], 40).state,
            SessionState::Starting
        );
    }

    #[test]
    fn the_dropdown_is_unknown_even_without_its_footer() {
        let rule = "─".repeat(40);
        let mut rows: Vec<String> = vec![rule.clone(), "> /".into(), rule];
        rows.extend(
            ["  /help        Show available commands", "   ↓ 9 more", ""].map(String::from),
        );
        rows.push("  ↑/↓ Navigate · enter Select · tab Complete".into());
        assert_eq!(classify(&rows, 40).state, SessionState::Unknown);
        rows.push("esc to cancel".into());
        assert_eq!(classify(&rows, 40).state, SessionState::Unknown);
    }

    #[test]
    fn short_rules_are_not_the_input_box() {
        // Transcript separators are 60 wide at 120 columns.
        let rows: Vec<String> = vec![
            "─".repeat(20),
            "> earlier prompt".into(),
            "".into(),
            "─".repeat(20),
            "? for shortcuts".into(),
        ];
        assert_eq!(classify(&rows, 40).state, SessionState::Unknown);
    }
}
