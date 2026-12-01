//! Panels: views that hold agy's keyboard until Esc closes them.
//!
//! Some slash commands open a view under agy's input box that takes every
//! key: `/usage` (a long text that scrolls), the `/model` picker, the
//! `/artifact` review. Typed text does not reach the input box while one is
//! open: agy drops it, or reads it as the panel's own keys (`y`/`n` in the
//! review). They look like this (agy 1.5.20, 120 columns):
//!
//! ```text
//! ────────────────────────────────  <- the input box, empty; a tall panel
//! >                                    pushes it to the top of the screen
//! ────────────────────────────────     (or off it)
//! └ Models & Quota                  <- title
//!   Account: someone@example.com    <- rows
//!     [██░░░░░░░░░░░░░░░░] 4.85%
//!   (1–27 of 30 lines)              <- scroll position, if it scrolls
//!
//!   ↑/↓ Scroll · pgup/pgdown Page · ctrl+end Bottom · ctrl+home Top · esc Close
//!                                 auto · Gemini 4 Neon · xhigh   <- status
//! ```
//!
//! The picker and the review end in `Keyboard: ↑/↓ Navigate ... esc Go
//! Back` (`esc Done`) instead, with a blank row before the status line.
//!
//! The rule is the same for all of them: the screen ends in a key hint row
//! that names `esc` with a capitalised verb (`esc Close`, `esc Go Back`), and
//! only the right-aligned status line (or nothing) is under it. agy's own
//! footers (`? for shortcuts`, `esc to cancel` under a card or the `/`
//! dropdown, `press ctrl+c again to exit`) sit on that last row instead, so
//! cards, the dropdown and the idle screen never match.

use crate::card::{is_blank, is_card_hint};
use crate::classify::input_box;
use crate::protocol::{Panel, PanelScroll};

/// The right-aligned status line (`auto · Gemini 4 Neon · xhigh`).
fn is_status(row: &str, cols: usize) -> bool {
    let indent = row.chars().take_while(|&c| c == ' ').count();
    !is_blank(row) && indent >= (cols / 3).max(20)
}

/// A key hint row that closes with Esc: `esc` and a capitalised verb, in a
/// row of key hints (`Keyboard: ...`, or one naming the arrow keys).
pub(crate) fn is_panel_hint(row: &str) -> bool {
    let t = row.trim();
    if is_card_hint(row) || t.starts_with("esc to cancel") {
        return false;
    }
    let keys = t.starts_with("Keyboard:") || t.contains("↑/↓") || t.contains("←/→");
    let esc = t.match_indices("esc ").any(|(i, _)| {
        let before = t[..i].chars().next_back();
        let after = t[i + 4..].chars().next();
        before.is_none_or(char::is_whitespace) && after.is_some_and(|c| c.is_ascii_uppercase())
    });
    keys && esc
}

/// `(1–27 of 30 lines)`.
fn parse_scroll(row: &str) -> Option<PanelScroll> {
    let inner = row.trim().strip_prefix('(')?.strip_suffix(" lines)")?;
    let (range, total) = inner.split_once(" of ")?;
    let (first, last) = range.split_once(['–', '-'])?;
    Some(PanelScroll {
        first: first.parse().ok()?,
        last: last.parse().ok()?,
        total: total.parse().ok()?,
    })
}

/// The panel on screen, if one holds the keyboard. `rows` are the screen's
/// rows as text, `cols` its width.
pub fn parse_panel(rows: &[String], cols: usize) -> Option<Panel> {
    let last = rows.iter().rposition(|r| !is_blank(r))?;
    // Under the hint row: at most the status line and a blank row.
    let hint = if is_status(&rows[last], cols) {
        (last.saturating_sub(3)..last)
            .rev()
            .find(|&i| !is_blank(&rows[i]))?
    } else {
        last
    };
    if !is_panel_hint(&rows[hint]) {
        return None;
    }
    // The panel starts under the input box, or at the top when a tall panel
    // pushed the box off the screen.
    let start = match input_box(&rows[..hint], cols) {
        Some((_, bottom)) => bottom + 1,
        None => 0,
    };
    let mut body: Vec<&str> = rows[start..hint].iter().map(|r| r.trim_end()).collect();
    while body.first().is_some_and(|r| r.is_empty()) {
        body.remove(0);
    }
    let first = *body.first()?;
    let title = if first.starts_with(' ') {
        String::new()
    } else {
        body.remove(0);
        first.strip_prefix("└ ").unwrap_or(first).trim().to_string()
    };
    let mut scroll = None;
    if let Some(at) = body.iter().rposition(|r| parse_scroll(r).is_some()) {
        scroll = parse_scroll(body[at]);
        body.remove(at);
    }
    while body.first().is_some_and(|r| r.is_empty()) {
        body.remove(0);
    }
    while body.last().is_some_and(|r| r.is_empty()) {
        body.pop();
    }
    if title.is_empty() && body.is_empty() {
        return None;
    }
    Some(Panel {
        title,
        rows: body.into_iter().map(str::to_string).collect(),
        hint: rows[hint].trim().to_string(),
        scroll,
    })
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    const STATUS: &str = "auto · Model One · high";

    /// A 120-column screen: `top` rows from row 0, `bottom` ending at the
    /// last row, blank rows in between.
    fn screen(top: &[&str], bottom: &[&str]) -> Vec<String> {
        let mut v: Vec<String> = top.iter().map(|s| s.to_string()).collect();
        while v.len() + bottom.len() < 40 {
            v.push(String::new());
        }
        v.extend(bottom.iter().map(|s| s.to_string()));
        v
    }

    fn status() -> String {
        format!("{}{STATUS}", " ".repeat(120 - STATUS.chars().count()))
    }

    fn rule() -> String {
        "─".repeat(120)
    }

    /// A quota panel like `/usage`, hand-made: the box pushed to the top.
    pub(crate) fn usage_screen() -> Vec<String> {
        let (rule, status) = (rule(), status());
        let rows = [
            "  ▄▀▀      ▀▀▄",
            "",
            &rule,
            ">",
            &rule,
            "└ Models & Quota",
            "",
            "  Account: user1@example.com",
            "",
            "FIRST MODELS",
            "  Models within this group: Model One, Model Two",
            "",
            "  Weekly Limit Remaining",
            "    [███████████░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░] 21.50%",
            "    Refreshes in 3d 1h 5m",
            "",
            "  │Within each group, models share a weekly limit.",
            "  (1–12 of 20 lines)",
            "",
            "  ↑/↓ Scroll · pgup/pgdown Page · ctrl+end Bottom · ctrl+home Top · esc Close",
            &status,
        ];
        screen(&[], &rows)
    }

    #[test]
    fn a_scrolling_panel_under_the_input_box() {
        let p = parse_panel(&usage_screen(), 120).expect("panel");
        assert_eq!(p.title, "Models & Quota");
        assert_eq!(p.rows[0], "  Account: user1@example.com");
        assert_eq!(
            p.rows.last().unwrap(),
            "  │Within each group, models share a weekly limit."
        );
        assert!(p
            .rows
            .iter()
            .any(|r| r.contains("[███") && r.ends_with("21.50%")));
        assert!(!p.rows.iter().any(|r| r.contains("lines)")), "{:?}", p.rows);
        assert_eq!(
            p.scroll,
            Some(PanelScroll {
                first: 1,
                last: 12,
                total: 20
            })
        );
        assert_eq!(
            p.hint,
            "↑/↓ Scroll · pgup/pgdown Page · ctrl+end Bottom · ctrl+home Top · esc Close"
        );
    }

    #[test]
    fn a_panel_taller_than_the_screen_starts_at_the_top() {
        let mut s = usage_screen();
        // The box and the row above it scrolled off.
        for row in s.iter_mut().take(5) {
            row.clear();
        }
        let p = parse_panel(&s, 120).expect("panel");
        assert_eq!(p.title, "Models & Quota");
    }

    #[test]
    fn a_picker_with_a_keyboard_row() {
        let (rule, status) = (rule(), status());
        let s = screen(
            &["> earlier prompt", "", "  A reply."],
            &[
                &rule,
                ">",
                &rule,
                "Switch Model",
                "",
                "  Search:",
                "          ────────────────────",
                "",
                "> Model One     (current)",
                "  Model Two",
                "",
                "Keyboard: ↑/↓ Navigate  ←/→ Effort  enter Select  esc Go Back",
                "",
                &status,
            ],
        );
        let p = parse_panel(&s, 120).expect("panel");
        assert_eq!(p.title, "Switch Model");
        assert_eq!(
            p.rows,
            [
                "  Search:",
                "          ────────────────────",
                "",
                "> Model One     (current)",
                "  Model Two"
            ]
        );
        assert_eq!(p.scroll, None);
        assert!(p.hint.ends_with("esc Go Back"));
    }

    #[test]
    fn a_review_panel_and_no_status_line() {
        let rule = rule();
        let s = screen(
            &[],
            &[
                &rule,
                ">",
                &rule,
                "Action required (1 left)",
                "› □ new plan.md   open  approve reject",
                "",
                "Keyboard: ↑/↓ Navigate  y/n Approve/reject  esc Done",
            ],
        );
        let p = parse_panel(&s, 120).expect("panel");
        assert_eq!(p.title, "Action required (1 left)");
        assert_eq!(p.rows, ["› □ new plan.md   open  approve reject"]);
    }

    #[test]
    fn cards_the_dropdown_and_the_idle_screen_are_not_panels() {
        let (rule, status) = (rule(), status());
        let footer = |left: &str| format!("{left}{}", &status[left.len()..]);
        // The `/` dropdown under the box.
        let dropdown = screen(
            &[],
            &[
                &rule,
                "> /us",
                &rule,
                "> /usage               View model quota usage",
                "",
                "  ↑/↓ Navigate · enter Select · tab Complete",
                &footer("esc to cancel"),
            ],
        );
        // A question card: its hint names `esc Skip`, over `esc to cancel`.
        let question = screen(
            &[],
            &[
                "Question",
                &rule,
                "Question 1/1: Which colour?",
                "> 1. Blue",
                "  2. Write-in...",
                "",
                "  ↑/↓ Navigate · enter Select · esc Skip",
                &footer("esc to cancel"),
            ],
        );
        let idle = screen(&[], &[&rule, ">", &rule, &footer("? for shortcuts")]);
        // Typing: the footer's left part is empty.
        let typing = screen(&[], &[&rule, "> hel", &rule, &status]);
        for s in [dropdown, question, idle, typing] {
            assert_eq!(parse_panel(&s, 120), None, "{s:?}");
        }
    }

    #[test]
    fn hint_rows() {
        assert!(is_panel_hint("  ↑/↓ Scroll · esc Close"));
        assert!(is_panel_hint("Keyboard: enter Select  esc Go Back"));
        assert!(
            !is_panel_hint("  ↑/↓ Navigate · enter Select · esc Skip"),
            "card hint"
        );
        assert!(!is_panel_hint("esc to cancel"));
        assert!(
            !is_panel_hint("Press esc Now to leave"),
            "not a key hint row"
        );
        assert!(!is_panel_hint("  ↑/↓ Scroll · esc close"));
        assert!(!is_panel_hint("  ↑/↓ Scroll · noesc Close"));
    }

    #[test]
    fn scroll_rows() {
        assert_eq!(
            parse_scroll("  (1–27 of 30 lines)"),
            Some(PanelScroll {
                first: 1,
                last: 27,
                total: 30
            })
        );
        assert_eq!(parse_scroll("(4-30 of 30 lines)").map(|s| s.first), Some(4));
        assert_eq!(parse_scroll("(of 30 lines)"), None);
        assert_eq!(parse_scroll("some (1–2 of 3 lines) text"), None);
    }
}
