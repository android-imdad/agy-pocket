//! Cards in terminals narrower than 120 columns: agy word-wraps long lines
//! and continues them at column 0. These screens are synthetic, laid out
//! like the recorded 120-column cards.

use agy_pocket_core::classify::classify;
use agy_pocket_core::emulator::Emulator;
use agy_pocket_core::engine::{Engine, Out};
use agy_pocket_core::protocol::{Card, CardKind, LocalMsg, SessionState};

const ROWS: usize = 40;
const COMMAND: &str =
    "echo hello from the phone with a much longer argument list that keeps on going > hello-from-the-phone.txt";

/// Word-wrap like agy: break at the last space that fits, continue at
/// column 0 with the next word, and hard-break words longer than the width.
fn wrap(text: &str, width: usize) -> Vec<String> {
    let indent: String = text.chars().take_while(|c| *c == ' ').collect();
    let mut lines = Vec::new();
    let mut line = indent.clone();
    for word in text[indent.len()..].split(' ') {
        let mut word = word.to_string();
        loop {
            let sep = if line.is_empty() || line == indent {
                ""
            } else {
                " "
            };
            if line.chars().count() + sep.len() + word.chars().count() <= width {
                line.push_str(sep);
                line.push_str(&word);
                break;
            }
            if line.is_empty() {
                // A word longer than the whole width.
                let head: String = word.chars().take(width).collect();
                word = word.chars().skip(width).collect();
                lines.push(head);
            } else {
                lines.push(std::mem::take(&mut line));
            }
        }
    }
    if !line.is_empty() {
        lines.push(line);
    }
    lines
}

fn bottom_aligned(card: Vec<String>, width: usize) -> Vec<String> {
    let mut rows = vec![String::new(); ROWS];
    rows[2] = "─".repeat(width / 2);
    rows[3] = "> Run the command from the phone".into();
    let footer = format!(
        "esc to cancel{:>w$}",
        "Gemini 4 Neon · xhigh",
        w = width - 13
    );
    let start = ROWS - 1 - card.len();
    for (i, r) in card.into_iter().enumerate() {
        rows[start + i] = r;
    }
    rows[ROWS - 1] = footer;
    rows
}

fn command_card(width: usize) -> Vec<String> {
    let mut card = vec![
        "● Bash(echo hello from the phone ...) (ctrl+o to expand)"
            .chars()
            .take(width)
            .collect(),
        String::new(),
        "Command".to_string(),
        "─".repeat(width),
        String::new(),
        "Requesting permission for:".to_string(),
    ];
    card.extend(wrap(&format!("   {COMMAND}"), width));
    card.push(String::new());
    card.push("Run this command?".into());
    card.extend(wrap("> 1. Yes, run command", width));
    card.extend(wrap(&format!("  2. Yes, and always allow in this conversation for commands that start with '{COMMAND}'"), width));
    card.extend(wrap(&format!("  3. Yes, and always allow for commands that start with '{COMMAND}' (Persist to settings.json)"), width));
    card.extend(wrap("  4. No, cancel", width));
    card.push(String::new());
    card.push("  ↑/↓ Navigate · tab Amend · ctrl+g edit/expand command".into());
    bottom_aligned(card, width)
}

fn question_card(width: usize) -> Vec<String> {
    let mut card = vec![
        "? Which colour should the banner use?".to_string(),
        String::new(),
        "Question".to_string(),
        "─".repeat(width),
        String::new(),
    ];
    card.extend(wrap(
        "Question 1/1: Before we start, which colour would you like the generated banner to use on the landing page?",
        width,
    ));
    card.push(String::new());
    card.extend(wrap("> 1. (Recommended) Blue", width));
    card.extend(wrap(
        "  2. Green, the same shade as the existing call-to-action buttons in the footer",
        width,
    ));
    card.extend(wrap("  3. Write-in...", width));
    card.push(String::new());
    card.push("  ↑/↓ Navigate · enter Select · esc Skip".into());
    bottom_aligned(card, width)
}

fn labels(c: &agy_pocket_core::card::ParsedCard) -> Vec<String> {
    c.options.iter().map(|o| o.label.clone()).collect()
}

fn check_command(rows: &[String], width: usize) {
    let c = classify(rows, width);
    assert_eq!(c.state, SessionState::Card, "{width} cols");
    let card = c.card.unwrap();
    assert_eq!(card.kind, CardKind::Command);
    assert_eq!(card.title, "Command");
    assert_eq!(card.question, "Run this command?");
    assert_eq!(card.summary.as_deref(), Some(COMMAND), "{width} cols");
    assert_eq!(
        labels(&card),
        [
            "Yes, run command".to_string(),
            format!("Yes, and always allow in this conversation for commands that start with '{COMMAND}'"),
            format!("Yes, and always allow for commands that start with '{COMMAND}' (Persist to settings.json)"),
            "No, cancel".to_string(),
        ],
        "{width} cols"
    );
    assert_eq!(card.highlighted(), Some(1));
    assert_eq!(
        card.options.iter().map(|o| o.index).collect::<Vec<_>>(),
        [1, 2, 3, 4]
    );
}

#[test]
fn command_card_wraps_at_80_and_60_columns() {
    for width in [80, 60] {
        let rows = command_card(width);
        // The setup really wraps: the command and options 2 and 3 span rows.
        assert!(wrap(&format!("   {COMMAND}"), width).len() > 1);
        assert!(rows.iter().all(|r| r.chars().count() <= width));
        check_command(&rows, width);
    }
}

#[test]
fn question_card_with_a_wrapped_question_and_option() {
    for width in [80, 60] {
        let c = classify(&question_card(width), width);
        let card = c.card.expect("question card");
        assert_eq!(card.kind, CardKind::Question);
        assert_eq!(
            card.question,
            "Question 1/1: Before we start, which colour would you like the generated banner to use on the landing page?"
        );
        assert_eq!(
            labels(&card),
            [
                "(Recommended) Blue",
                "Green, the same shade as the existing call-to-action buttons in the footer",
                "Write-in..."
            ]
        );
        assert!(card.write_in);
    }
}

/// Draw rows on an emulator of that width, row by row with CUP.
fn draw(rows: &[String]) -> Vec<u8> {
    let mut out = b"\x1b[?1049h\x1b[H\x1b[2J".to_vec();
    for (i, r) in rows.iter().enumerate() {
        out.extend(format!("\x1b[{};1H{r}", i + 1).as_bytes());
    }
    out
}

#[test]
fn wrapped_card_through_the_emulator_and_engine() {
    for width in [80u16, 60] {
        let rows = command_card(width as usize);
        let mut emu = Emulator::new(width, ROWS as u16, false);
        emu.feed(&draw(&rows));
        check_command(&emu.rows_text(), width as usize);

        let mut e = Engine::new("s", width, ROWS as u16, false);
        let mut out = e.on_output(b"\x07\x1b]9;Antigravity CLI needs tool confirmation\x07", 0);
        out.extend(e.on_output(&draw(&rows), 1));
        for t in (10..400).step_by(10) {
            out.extend(e.on_tick(t));
        }
        let cards: Vec<Card> = out
            .into_iter()
            .filter_map(|o| match o {
                Out::Msg(LocalMsg::Card { card, .. }) => Some(card),
                _ => None,
            })
            .collect();
        assert_eq!(cards.len(), 1, "{width} cols");
        assert_eq!(cards[0].summary.as_deref(), Some(COMMAND));
        assert_eq!(cards[0].options.len(), 4);
        assert!(cards[0].options[2]
            .label
            .ends_with("(Persist to settings.json)"));
    }
}

#[test]
fn wrap_helper_matches_the_recorded_break() {
    // The live 120-column row broke option 3 before "settings.json)".
    let w = wrap(
        "  3. Yes, and always allow for commands that start with 'echo hello from the phone > hello.txt' (Persist to settings.json)",
        120,
    );
    assert_eq!(
        w,
        [
            "  3. Yes, and always allow for commands that start with 'echo hello from the phone > hello.txt' (Persist to",
            "settings.json)"
        ]
    );
}

/// agy elides the middle of a long path in the tool line to fit the width.
fn elide(path: &str, room: usize) -> String {
    let chars: Vec<char> = path.chars().collect();
    if chars.len() <= room {
        return path.to_string();
    }
    let keep = room.saturating_sub(3);
    let head: String = chars[..keep / 2].iter().collect();
    let tail: String = chars[chars.len() - (keep - keep / 2)..].iter().collect();
    format!("{head}...{tail}")
}

fn file_card(width: usize, path: &str, path_rows: Vec<String>) -> Vec<String> {
    let tool = format!("● Create({}) (ctrl+o to expand)", elide(path, width - 30));
    assert!(tool.chars().count() <= width);
    let mut card = vec![
        tool,
        String::new(),
        "Create file".to_string(),
        "─".repeat(width),
        String::new(),
    ];
    card.extend(path_rows);
    card.push("  1  +  hi".into());
    card.push(String::new());
    card.push("Allow creation of this file?".into());
    card.push("> 1. Yes, allow creation".into());
    card.push("  2. No, deny creation".into());
    card.push(String::new());
    card.push("  ↑/↓ Navigate · f full diff".into());
    bottom_aligned(card, width)
}

#[test]
fn file_card_with_a_wrapped_or_clipped_path() {
    let path = "/home/dev/projects/website/site/src/content/notes/hello-from-the-phone.txt";
    for width in [80usize, 60] {
        // Wrapped: the path continues on the next row (inside the long token,
        // so the first row fills the width).
        let rows: Vec<String> = path
            .chars()
            .collect::<Vec<_>>()
            .chunks(width)
            .map(|c| c.iter().collect())
            .collect();
        let c = classify(&file_card(width, path, rows), width)
            .card
            .expect("file card");
        assert_eq!(c.kind, CardKind::File);
        assert_eq!(c.question, "Allow creation of this file?");
        assert_eq!(c.summary.as_deref(), Some(path), "{width} cols");
        assert_eq!(labels(&c), ["Yes, allow creation", "No, deny creation"]);
        assert!(c.detail.iter().any(|d| d == "  1  +  hi"));

        // Clipped at the edge, as at 120 columns in Phase 0: the summary comes
        // from the tool line, which keeps the file name.
        let clipped: String = path.chars().take(width).collect();
        let c = classify(&file_card(width, path, vec![clipped]), width)
            .card
            .expect("file card");
        let s = c.summary.unwrap();
        // At 80 columns the path fits and is used as is; at 60 it is clipped
        // and the elided tool line wins.
        assert!(s.ends_with("-phone.txt"), "{width}: {s}");
        assert_eq!(s.contains("..."), width == 60, "{width}: {s}");
    }
}
