//! Replay every recorded agy 1.5.20 fixture through the engine and check the
//! states, cards and events it reports.

use std::path::PathBuf;

use agy_pocket_core::classify::classify;
use agy_pocket_core::emulator::Emulator;
use agy_pocket_core::engine::{Engine, Out};
use agy_pocket_core::protocol::{Card, CardKind, LocalMsg, Panel, SessionState};

fn fixture_dir(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../fixtures/agy-1.5.20")
        .join(name)
}

struct Chunk {
    t: u64,
    off: usize,
    len: usize,
}

fn chunks(name: &str) -> (Vec<u8>, Vec<Chunk>) {
    let dir = fixture_dir(name);
    let data = std::fs::read(dir.join("output.bin")).unwrap();
    let timeline = std::fs::read_to_string(dir.join("timeline.jsonl")).unwrap();
    let chunks = timeline
        .lines()
        .map(|l| serde_json::from_str::<serde_json::Value>(l).unwrap())
        .filter(|v| v["kind"] == "out")
        .map(|v| Chunk {
            t: v["t_ms"].as_u64().unwrap(),
            off: v["off"].as_u64().unwrap() as usize,
            len: v["len"].as_u64().unwrap() as usize,
        })
        .collect();
    (data, chunks)
}

/// Feed the recorded output at its recorded times, ticking every 10 ms, then
/// keep ticking for 3 s. Returns every message except screens and the chat
/// view (`tests/chat.rs` checks that).
fn replay(name: &str) -> (Vec<LocalMsg>, Engine) {
    let (data, chunks) = chunks(name);
    let mut e = Engine::new("s", 120, 40, false);
    let mut out = Vec::new();
    let mut now = 0;
    for c in &chunks {
        while now + 10 <= c.t {
            now += 10;
            out.extend(e.on_tick(now));
        }
        now = now.max(c.t);
        out.extend(e.on_output(&data[c.off..c.off + c.len], now));
    }
    let end = now + 3000;
    while now < end {
        now += 10;
        out.extend(e.on_tick(now));
    }
    let msgs = out
        .into_iter()
        .filter_map(|o| match o {
            Out::Msg(
                LocalMsg::Screen { .. }
                | LocalMsg::ChatSnapshot { .. }
                | LocalMsg::ChatAppend { .. }
                | LocalMsg::ChatUpdate { .. },
            ) => None,
            Out::Msg(m) => Some(m),
            Out::Pty(_) => panic!("engine wrote to the PTY without input"),
            Out::Settled { .. } => panic!("an input outcome without input"),
        })
        .collect();
    (msgs, e)
}

fn states(msgs: &[LocalMsg]) -> Vec<SessionState> {
    msgs.iter()
        .filter_map(|m| {
            if let LocalMsg::State { state, .. } = m {
                Some(*state)
            } else {
                None
            }
        })
        .collect()
}

fn cards(msgs: &[LocalMsg]) -> Vec<Card> {
    msgs.iter()
        .filter_map(|m| {
            if let LocalMsg::Card { card, .. } = m {
                Some(card.clone())
            } else {
                None
            }
        })
        .collect()
}

fn panels(msgs: &[LocalMsg]) -> Vec<Option<Panel>> {
    msgs.iter()
        .filter_map(|m| match m {
            LocalMsg::Panel { panel, .. } => Some(panel.clone()),
            _ => None,
        })
        .collect()
}

fn count(msgs: &[LocalMsg], ty: &str) -> usize {
    msgs.iter()
        .filter(|m| serde_json::to_value(m).unwrap()["type"] == ty)
        .count()
}

fn labels(c: &Card) -> Vec<&str> {
    c.options.iter().map(|o| o.label.as_str()).collect()
}

fn highlighted(c: &Card) -> Vec<u32> {
    c.options
        .iter()
        .filter(|o| o.highlighted)
        .map(|o| o.index)
        .collect()
}

/// Every non-screen message, as `type` or `state:<state>`, for readable
/// sequence assertions.
fn trace(msgs: &[LocalMsg]) -> Vec<String> {
    msgs.iter()
        .map(|m| {
            let v = serde_json::to_value(m).unwrap();
            match m {
                LocalMsg::State { .. } => format!("state:{}", v["state"].as_str().unwrap()),
                LocalMsg::Card { card, .. } => format!("card:{}", card.id),
                LocalMsg::CardResolved { card_id, .. } => format!("resolved:{card_id}"),
                _ => v["type"].as_str().unwrap().to_string(),
            }
        })
        .collect()
}

/// Render a fixture's whole `output.bin` and classify the final screen.
fn final_classification(name: &str) -> agy_pocket_core::classify::Classified {
    let (data, _) = chunks(name);
    let mut emu = Emulator::new(120, 40, false);
    emu.feed(&data);
    emu.flush_sync(true);
    classify(&emu.rows_text(), 120)
}

#[test]
fn trust_prompt() {
    let (msgs, e) = replay("trust-prompt");
    let c = &cards(&msgs)[0];
    assert_eq!(c.kind, CardKind::Trust);
    assert_eq!(c.question, "Do you trust the contents of this project?");
    assert_eq!(labels(c), ["Yes, I trust this folder", "No, exit"]);
    assert_eq!(highlighted(c), [1]);
    assert!(
        c.detail[0].ends_with("/scratchpad/agy-fixtures-ws"),
        "{:?}",
        c.detail
    );
    assert_eq!(c.summary.as_deref(), Some(c.detail[0].as_str()));
    assert_eq!(
        trace(&msgs),
        ["state:card", "card:c1", "resolved:c1", "state:idle"]
    );
    assert_eq!(e.state(), SessionState::Idle);
}

#[test]
fn idle_finished() {
    let (msgs, e) = replay("idle-finished");
    assert_eq!(
        trace(&msgs),
        [
            "state:card",
            "card:c1",
            "resolved:c1",
            "state:idle",
            "state:working",
            "state:idle",
            "finished"
        ]
    );
    assert_eq!(e.state(), SessionState::Idle);
}

#[test]
fn idle_finished_appleterm() {
    let (msgs, e) = replay("idle-finished-appleterm");
    assert_eq!(
        trace(&msgs),
        ["state:idle", "state:working", "state:idle", "finished"]
    );
    assert_eq!(e.state(), SessionState::Idle);
}

#[test]
fn command_approval() {
    let (msgs, e) = replay("command-approval");
    let cs = cards(&msgs);
    let c = cs.iter().find(|c| c.kind == CardKind::Command).unwrap();
    assert_eq!(c.title, "Command");
    assert_eq!(c.question, "Run this command?");
    assert_eq!(c.summary.as_deref(), Some("echo hello"));
    assert_eq!(c.detail, ["Requesting permission for:", "   echo hello"]);
    assert_eq!(
        labels(c),
        [
            "Yes, run command",
            "Yes, and always allow in this conversation for commands that start with 'echo'",
            "Yes, and always allow for commands that start with 'echo' (Persist to settings.json)",
            "No, cancel"
        ]
    );
    assert_eq!(
        c.options.iter().map(|o| o.index).collect::<Vec<_>>(),
        [1, 2, 3, 4]
    );
    assert_eq!(highlighted(c), [1]);
    assert!(!c.write_in);
    // Down moved the highlight: same card id, updated.
    let moved = cs.iter().filter(|x| x.id == c.id).nth(1).unwrap();
    assert_eq!(highlighted(moved), [2]);
    // Two turns finished: the Auto-mode echo, then the approved echo.
    assert_eq!(count(&msgs, "finished"), 2);
    assert_eq!(
        count(&msgs, "card_resolved"),
        2,
        "trust card and command card"
    );
    assert_eq!(e.state(), SessionState::Idle);
    // The bell comes before the card is drawn: working precedes the card.
    let st = states(&msgs);
    let card_at = st.iter().rposition(|s| *s == SessionState::Card).unwrap();
    assert_eq!(st[card_at - 1], SessionState::Working);
}

#[test]
fn command_approval_wrapped() {
    // Synthetic, with rows 25-39 verbatim from the M1 emulator run.
    let (msgs, e) = replay("command-approval-wrapped");
    let expected: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string(fixture_dir("command-approval-wrapped").join("fixture.json"))
            .unwrap(),
    )
    .unwrap();
    let want = &expected["expected"];
    let cs = cards(&msgs);
    assert_eq!(cs.len(), 1);
    let c = &cs[0];
    assert_eq!(c.kind, CardKind::Command);
    assert_eq!(c.title, want["title"]);
    assert_eq!(c.question, want["question"]);
    assert_eq!(c.summary.as_deref(), want["summary"].as_str());
    assert_eq!(serde_json::to_value(&c.detail).unwrap(), want["detail"]);
    for (o, w) in c.options.iter().zip(want["options"].as_array().unwrap()) {
        assert_eq!(o.index as u64, w["index"].as_u64().unwrap());
        assert_eq!(o.label, w["label"].as_str().unwrap());
        assert_eq!(o.highlighted, w["highlighted"].as_bool().unwrap());
    }
    assert_eq!(c.options.len(), 4);
    assert_eq!(e.state(), SessionState::Card);
    assert_eq!(
        trace(&msgs),
        ["state:idle", "state:working", "state:card", "card:c1"]
    );
}

#[test]
fn command_approval_sync() {
    let (msgs, e) = replay("command-approval-sync");
    let c = cards(&msgs)
        .into_iter()
        .find(|c| c.kind == CardKind::Command)
        .unwrap();
    assert_eq!(c.detail, ["Requesting permission for:", "   echo bye"]);
    assert_eq!(labels(&c).len(), 4);
    assert_eq!(labels(&c)[3], "No, cancel");
    assert_eq!(e.state(), SessionState::Card);
    // The Auto-mode `rm hello.txt` turn before it finished with a bell.
    assert_eq!(count(&msgs, "finished"), 1);
    assert_eq!(count(&msgs, "card_resolved"), 0);
}

#[test]
fn idle_interrupted() {
    let (msgs, e) = replay("idle-interrupted");
    assert_eq!(e.state(), SessionState::Interrupted);
    let t = trace(&msgs);
    let tail: Vec<&str> = t.iter().map(|s| s.as_str()).rev().take(3).collect();
    assert_eq!(tail, ["state:interrupted", "resolved:c1", "card:c1"]);
    // Esc ends the turn without "finished" (only the earlier turn finished).
    assert_eq!(count(&msgs, "finished"), 1);
}

#[test]
fn file_create_approval() {
    let (msgs, e) = replay("file-create-approval");
    let c = cards(&msgs)
        .into_iter()
        .find(|c| c.kind == CardKind::File)
        .unwrap();
    assert_eq!(c.title, "Create file");
    assert_eq!(c.question, "Allow creation of this file?");
    let path = c.summary.as_deref().unwrap();
    // The path row is clipped at 120 columns; the tool line keeps the name.
    assert!(
        path.starts_with("/private/tmp/claude-501/")
            && path.ends_with("/agy-fixtures-ws/hello.txt"),
        "{path}"
    );
    assert_eq!(labels(&c), ["Yes, allow creation", "No, deny creation"]);
    assert!(c.detail.iter().any(|d| d == "  1  +  hi"), "{:?}", c.detail);
    assert!(c.detail[0].starts_with("/private/tmp/claude-501/"));
    assert_eq!(count(&msgs, "finished"), 3);
    assert_eq!(e.state(), SessionState::Idle);
}

#[test]
fn question_with_write_in() {
    let (msgs, e) = replay("question");
    let qs: Vec<Card> = cards(&msgs)
        .into_iter()
        .filter(|c| c.kind == CardKind::Question)
        .collect();
    let q = &qs[0];
    assert_eq!(q.title, "Question");
    assert_eq!(q.question, "Question 1/1: Which colour do you prefer?");
    assert_eq!(q.summary.as_deref(), Some(q.question.as_str()));
    assert_eq!(
        labels(q),
        [
            "(Recommended) Blue",
            "Green",
            "Red",
            "Yellow",
            "Write-in..."
        ]
    );
    assert!(q.write_in);
    assert!(q.options[4].write_in);
    assert!(!q.answer_open);
    assert!(q.detail.is_empty());
    // "5" opened the box, then "Teal" was typed: same card, updated twice.
    assert!(qs.iter().all(|c| c.id == q.id));
    let open = qs.iter().find(|c| c.answer_open).unwrap();
    assert_eq!(open.answer_text.as_deref(), Some(""));
    assert_eq!(highlighted(open), [5]);
    assert_eq!(qs.last().unwrap().answer_text.as_deref(), Some("Teal"));
    let t = trace(&msgs);
    let resolved = t
        .iter()
        .position(|s| *s == format!("resolved:{}", q.id))
        .unwrap();
    assert!(t[resolved..].contains(&"finished".to_string()));
    assert_eq!(count(&msgs, "finished"), 4);
    assert_eq!(e.state(), SessionState::Idle);
}

#[test]
fn plan_review() {
    let (msgs, e) = replay("plan-review");
    let c = cards(&msgs).into_iter().next().unwrap();
    assert_eq!(c.kind, CardKind::Command);
    assert_eq!(c.detail, ["Requesting permission for:", "   ls -la"]);
    // Plan written ("ready for input"), then the reply after the rejection.
    assert_eq!(count(&msgs, "finished"), 2);
    // The /artifact dropdown is not a card.
    assert_eq!(cards(&msgs).len(), 1);
    assert!(states(&msgs).contains(&SessionState::Unknown), "slash menu");
    assert_eq!(e.state(), SessionState::Idle);
    // The review it opens holds the keyboard (`y`/`n` decide): a panel. `n`
    // marks the plan rejected, then the review closes.
    let p = panels(&msgs);
    assert_eq!(p.len(), 3, "{p:?}");
    let review = p[0].as_ref().expect("open");
    assert_eq!(review.title, "Action required (1 left)");
    assert_eq!(
        review.rows,
        ["› □ new implementation_plan.md   open  approve reject"]
    );
    assert!(
        review
            .hint
            .starts_with("Keyboard: ↑/↓ Navigate  y/n Approve/reject")
            && review.hint.ends_with("esc Done"),
        "{}",
        review.hint
    );
    assert_eq!(review.scroll, None);
    // Its keys, from the hint row: the phone shows them as buttons.
    let actions: Vec<(&str, &str)> = review
        .actions
        .iter()
        .map(|a| (a.id.as_str(), a.label.as_str()))
        .collect();
    assert_eq!(
        actions,
        [
            ("y", "Approve"),
            ("n", "Reject"),
            ("shift+a", "Approve all"),
            ("p", "Preview")
        ]
    );
    assert_eq!(review.close_label.as_deref(), Some("Done"));
    assert_eq!(review.id, "p1");
    let rejected = p[1].as_ref().expect("still open");
    assert_eq!(rejected.id, "p1", "the same panel, its item marked");
    assert_eq!(
        rejected.rows,
        ["› ✗ rejected implementation_plan.md   open  approve reject"]
    );
    assert_eq!(p[2], None, "closed");
    assert_eq!(e.panel(), None);
}

#[test]
fn no_other_recording_shows_a_panel() {
    for name in [
        "chat-session",
        "command-approval",
        "command-approval-sync",
        "command-approval-wrapped",
        "file-create-approval",
        "idle-finished",
        "idle-finished-appleterm",
        "idle-interrupted",
        "question",
        "session-exit",
        "trust-prompt",
    ] {
        let (msgs, _) = replay(name);
        assert!(panels(&msgs).is_empty(), "{name}");
    }
}

#[test]
fn session_exit() {
    let (msgs, e) = replay("session-exit");
    let st = states(&msgs);
    assert!(st.contains(&SessionState::ExitPending));
    assert_eq!(
        e.state(),
        SessionState::Unknown,
        "normal screen with the resume hint"
    );
    let kinds: Vec<CardKind> = cards(&msgs).iter().map(|c| c.kind).collect();
    assert!(kinds.contains(&CardKind::Trust));
    assert!(kinds.contains(&CardKind::Command));
    assert!(kinds.contains(&CardKind::File));
    assert!(kinds.contains(&CardKind::Question));
    assert_eq!(count(&msgs, "finished"), 4);
}

#[test]
fn chat_session() {
    let (msgs, e) = replay("chat-session");
    // Trust dialog, then three turns that each end with "ready for input".
    assert_eq!(cards(&msgs).len(), 1);
    assert_eq!(cards(&msgs)[0].kind, CardKind::Trust);
    assert_eq!(count(&msgs, "finished"), 3);
    assert_eq!(e.state(), SessionState::Unknown, "agy exited with /exit");
}

#[test]
fn final_screens_classify_as_expected() {
    for (name, want) in [
        ("trust-prompt", SessionState::Idle),
        ("idle-finished", SessionState::Idle),
        ("command-approval", SessionState::Idle),
        ("command-approval-sync", SessionState::Card),
        ("command-approval-wrapped", SessionState::Card),
        ("idle-interrupted", SessionState::Interrupted),
        ("file-create-approval", SessionState::Idle),
        ("question", SessionState::Idle),
        ("plan-review", SessionState::Idle),
        ("idle-finished-appleterm", SessionState::Idle),
        ("session-exit", SessionState::Unknown),
        ("chat-session", SessionState::Unknown),
    ] {
        assert_eq!(final_classification(name).state, want, "{name}");
    }
}

#[test]
fn every_fixture_has_a_test() {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../fixtures/agy-1.5.20");
    let mut names: Vec<String> = std::fs::read_dir(dir)
        .unwrap()
        .filter_map(|e| e.ok())
        .filter(|e| e.path().is_dir())
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .collect();
    names.sort();
    assert_eq!(
        names,
        [
            "chat-session",
            "command-approval",
            "command-approval-sync",
            "command-approval-wrapped",
            "file-create-approval",
            "idle-finished",
            "idle-finished-appleterm",
            "idle-interrupted",
            "plan-review",
            "question",
            "session-exit",
            "trust-prompt"
        ]
    );
}
