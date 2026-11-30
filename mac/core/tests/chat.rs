//! The chat view, rebuilt from recorded agy 1.5.20 sessions.
//!
//! Each fixture is replayed through the engine chunk by chunk at its
//! recorded times, and the chat it builds is compared with
//! `chat-transcript.txt` in the fixture's directory. To rewrite those files
//! after a deliberate change, run with `UPDATE_CHAT_TRANSCRIPTS=1` and review
//! the diff.

use std::path::PathBuf;

use agy_pocket_core::chat::{transcript, ChatMirror};
use agy_pocket_core::emulator::Emulator;
use agy_pocket_core::engine::{Engine, Out};
use agy_pocket_core::protocol::{ChatBody, ChatMessage, LocalMsg, Run, ToolStatus};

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

/// What a replay produced: the engine's chat, and the chat a phone builds
/// from the `chat_*` messages the engine sent.
struct Replay {
    chat: Vec<ChatMessage>,
    mirrored: Vec<ChatMessage>,
}

fn chat_msgs(out: Vec<Out>, mirror: &mut ChatMirror) {
    for o in out {
        if let Out::Msg(m) = o {
            if m.chat_session().is_some() {
                assert!(
                    mirror.apply(&m).is_some(),
                    "a chat message that changes nothing: {m:?}"
                );
            }
        }
    }
}

/// Feed the recorded output at its recorded times, ticking every 10 ms.
fn replay(name: &str) -> Replay {
    let (data, chunks) = chunks(name);
    let mut e = Engine::new("s", 120, 40, false);
    let mut mirror = ChatMirror::default();
    let mut now = 0;
    for c in &chunks {
        while now + 10 <= c.t {
            now += 10;
            chat_msgs(e.on_tick(now), &mut mirror);
        }
        now = now.max(c.t);
        chat_msgs(e.on_output(&data[c.off..c.off + c.len], now), &mut mirror);
    }
    let end = now + 3000;
    while now < end {
        now += 10;
        chat_msgs(e.on_tick(now), &mut mirror);
    }
    Replay {
        chat: e.chat().messages(),
        mirrored: mirror.messages().cloned().collect(),
    }
}

/// Compare with (or, with `UPDATE_CHAT_TRANSCRIPTS`, write) the fixture's
/// `chat-transcript.txt`.
fn golden(name: &str, got: &str) {
    let path = fixture_dir(name).join("chat-transcript.txt");
    if std::env::var_os("UPDATE_CHAT_TRANSCRIPTS").is_some() {
        std::fs::write(&path, got).unwrap();
        return;
    }
    let want = std::fs::read_to_string(&path).unwrap_or_default();
    if got != want {
        let first = got
            .lines()
            .zip(want.lines())
            .position(|(a, b)| a != b)
            .unwrap_or(got.lines().count().min(want.lines().count()));
        panic!(
            "{name}: the chat differs from {} at line {}:\n got:  {:?}\n want: {:?}\n\nwhole chat:\n{got}",
            path.display(),
            first + 1,
            got.lines().nth(first),
            want.lines().nth(first),
        );
    }
}

fn checked(name: &str) -> Vec<ChatMessage> {
    let r = replay(name);
    assert_eq!(
        r.mirrored, r.chat,
        "{name}: the chat_* messages rebuild the same chat"
    );
    golden(name, &transcript(&r.chat));
    r.chat
}

fn text(m: &ChatMessage) -> &str {
    match &m.body {
        ChatBody::User { text } | ChatBody::Agent { text } | ChatBody::Notice { text } => text,
        _ => "",
    }
}

fn kinds(chat: &[ChatMessage]) -> Vec<String> {
    chat.iter()
        .map(|m| {
            serde_json::to_value(m).unwrap()["kind"]
                .as_str()
                .unwrap()
                .to_string()
        })
        .collect()
}

/// No header row (logo, title, account, model, folder), spinner, tip or
/// token-stats row in any message.
fn assert_clean(name: &str, chat: &[ChatMessage]) {
    let all = transcript(chat);
    for bad in [
        "Antigravity CLI 1.",
        "@example.com",
        "(Google AI Pro)",
        "Gemini 4 Neon",
        "▀",
        "Working...",
        "Generating...",
        "Tip:",
        " thinking",
        "esc to cancel",
        "? for shortcuts",
        "/artifact to review",
    ] {
        assert!(!all.contains(bad), "{name}: {bad:?} in the chat:\n{all}");
    }
    // The header's folder row (cut off at the right edge). Tool rows may
    // show paths under it.
    for m in chat {
        for l in text(m).lines() {
            assert!(
                !l.starts_with("/private/") && !l.ends_with("scratchpa"),
                "{name}: header row {l:?} in #{}",
                m.id
            );
        }
    }
    // The recordings were scrubbed to `user1`; nothing else may follow
    // `-Users-` in a path.
    for (i, _) in all.match_indices("-Users-") {
        assert!(
            all[i..].starts_with("-Users-user1-"),
            "{name}: {}",
            &all[i..(i + 30).min(all.len())]
        );
    }
}

/// What `chat-transcript.txt` of `chat-session` says, spelled out.
fn check_chat_session(chat: &[ChatMessage]) {
    assert_clean("chat-session", chat);
    assert_eq!(
        kinds(chat),
        ["user", "agent", "user", "tool", "agent", "user", "agent"]
    );
    let ids: Vec<u64> = chat.iter().map(|m| m.id).collect();
    assert_eq!(ids, [1, 2, 3, 4, 5, 6, 7], "nothing dropped or doubled");
    assert_eq!(
        text(&chat[0]),
        "In 3 short paragraphs, explain what a pseudo-terminal is. Put the key terms in bold, add a bulleted list of three common uses, and end with a 3-line fenced shell code block. Do not use any tools."
    );
    assert_eq!(
        text(&chat[2]),
        "Run `ls -la` in the terminal and tell me how many entries it lists."
    );
    assert_eq!(
        text(&chat[5]),
        "Reply in plain text with the numbers 1 to 90, one number per line, and nothing else. Do not use any tools."
    );

    // Turn 1: three paragraphs, three bullets, a three-line code block.
    let turn1 = text(&chat[1]);
    let blocks: Vec<&str> = turn1.split("\n\n").collect();
    assert_eq!(blocks.len(), 5, "{turn1}");
    for p in &blocks[..3] {
        assert!(
            !p.contains('\n') && !p.starts_with("- "),
            "a paragraph: {p}"
        );
    }
    assert!(blocks[0].starts_with("A **pseudo-terminal** (**PTY**) is a virtual device pair"));
    for term in [
        "**operating system kernel**",
        "**TTY**",
        "**master**",
        "**slave**",
        "**line discipline**",
        "**job control**",
    ] {
        assert!(turn1.contains(term), "{term} in {turn1}");
    }
    let bullets: Vec<&str> = blocks[3].lines().collect();
    assert_eq!(bullets.len(), 3);
    assert!(bullets.iter().all(|b| b.starts_with("- **")));
    assert!(bullets[0].ends_with("a local **shell** to the slave side."));
    assert_eq!(blocks[4], "```\ntty\nls -l \"$(tty)\"\nstty size\n```");

    // Turn 2: the tool row as agy left it (collapsed), then four bullets.
    assert_eq!(
        chat[3].body,
        ChatBody::Tool {
            name: "Bash".into(),
            args: "ls -la".into(),
            status: ToolStatus::Done,
            output: vec![],
        }
    );
    assert_eq!(
        text(&chat[4]),
        "`ls -la` lists **4 entries**:\n\n- `.` (current directory)\n- `..` (parent directory)\n- notes.txt\n- src"
    );

    // Turn 3: 1 to 90, each once and in order, although only 56..90 are on
    // the last screen.
    let numbers: Vec<String> = (1..=90).map(|n| n.to_string()).collect();
    assert_eq!(text(&chat[6]), numbers.join("\n"));
}

#[test]
fn chat_session_golden() {
    let chat = checked("chat-session");
    check_chat_session(&chat);
}

// ---------------------------------------------------------------- resize

/// A cell of a screen row, for re-laying a screen out.
#[derive(Clone)]
struct Cell {
    c: char,
    fg: Option<String>,
    b: bool,
    u: bool,
}

fn cells(row: &[Run]) -> Vec<Cell> {
    let mut out: Vec<Cell> = row
        .iter()
        .flat_map(|r| {
            r.t.chars().map(|c| Cell {
                c,
                fg: r.fg.clone(),
                b: r.b,
                u: r.u,
            })
        })
        .collect();
    while out.last().is_some_and(|c| c.c == ' ') {
        out.pop();
    }
    out
}

fn text_of(row: &[Cell]) -> String {
    row.iter().map(|c| c.c).collect()
}

fn is_rule(row: &[Cell], min: usize) -> bool {
    row.len() >= min && row.iter().all(|c| c.c == '─')
}

fn indent(row: &[Cell]) -> usize {
    row.iter().take_while(|c| c.c == ' ').count()
}

/// The cells of a row from `from` on, split into words.
fn split_words(row: &[Cell], from: usize) -> Vec<Vec<Cell>> {
    let mut words: Vec<Vec<Cell>> = Vec::new();
    let mut cur = Vec::new();
    for c in row.iter().skip(from) {
        if c.c == ' ' {
            if !cur.is_empty() {
                words.push(std::mem::take(&mut cur));
            }
        } else {
            cur.push(c.clone());
        }
    }
    if !cur.is_empty() {
        words.push(cur);
    }
    words
}

/// A recorded 120-column screen as agy would draw it `cols` wide: the
/// transcript re-wrapped (agy wraps at `cols - 3`, continues at column 2),
/// the newest rows kept when it no longer fits, rules and the rows below the
/// input box resized or cut. A test oracle, written apart from the chat
/// module on purpose.
fn relayout(lines: &[Vec<Run>], cols: usize) -> Vec<Vec<Cell>> {
    let rows: Vec<Vec<Cell>> = lines.iter().map(|r| cells(r)).collect();
    let n = rows.len();
    let cut = |r: &[Cell]| -> Vec<Cell> { r.iter().take(cols).cloned().collect() };
    let full_rule = |r: &[Cell]| -> Vec<Cell> {
        let style = r[0].clone();
        (0..cols)
            .map(|_| Cell {
                c: '─',
                ..style.clone()
            })
            .collect()
    };
    let top = (0..n.saturating_sub(2))
        .rev()
        .find(|&i| is_rule(&rows[i], 119) && text_of(&rows[i + 1]).starts_with('>'));
    let Some(top) = top else {
        return rows.iter().map(|r| cut(r)).collect();
    };
    // The live area above the box (spinner, tip) stays where it is.
    let live = (top.saturating_sub(4)..top)
        .find(|&i| {
            let t = text_of(&rows[i]);
            t.starts_with("└ ")
                || t.chars()
                    .next()
                    .is_some_and(|c| ('\u{2800}'..='\u{28ff}').contains(&c))
        })
        .unwrap_or(top);
    // The header (everything above the first rule) is cut at `cols - 2`, as
    // agy cuts its folder row.
    let first_rule = (0..live).find(|&i| is_rule(&rows[i], 60)).unwrap_or(live);
    let starts_item = |r: &[Cell]| {
        let t = text_of(r);
        let rest = t.trim_start();
        indent(r) == 0
            || rest.starts_with("• ")
            || rest.starts_with('⎿')
            || rest.chars().next().is_some_and(|c| c.is_ascii_digit())
    };
    // Logical lines: (first-row prefix cells, words), or a row kept as is.
    enum Line {
        Text(Vec<Cell>, Vec<Vec<Cell>>),
        Keep(Vec<Cell>),
    }
    let mut out_lines: Vec<Line> = Vec::new();
    let mut i = 0;
    while i < live {
        let r = &rows[i];
        if i < first_rule {
            out_lines.push(Line::Keep(r.iter().take(cols - 2).cloned().collect()));
            i += 1;
            continue;
        }
        let t = text_of(r);
        let k = indent(r);
        let rest = &t[k..];
        let wrappable = !r.is_empty()
            && !is_rule(r, 20)
            && ((k == 0 && t.starts_with("> ")) || (k == 2 && !rest.starts_with('⎿')));
        if !wrappable {
            out_lines.push(Line::Keep(r.clone()));
            i += 1;
            continue;
        }
        let from = if rest.starts_with("• ") || t.starts_with("> ") {
            k + 2
        } else {
            k
        };
        let prefix: Vec<Cell> = r[..from].to_vec();
        let mut words = split_words(r, from);
        let mut j = i + 1;
        while j < live {
            let next = &rows[j];
            if next.is_empty() || indent(next) != 2 || starts_item(next) {
                break;
            }
            let first = split_words(next, 2).first().map_or(0, |w| w.len());
            if rows[j - 1].len() + 1 + first <= 117 {
                break;
            }
            words.extend(split_words(next, 2));
            j += 1;
        }
        out_lines.push(Line::Text(prefix, words));
        i = j;
    }
    let w = cols - 3;
    let mut body: Vec<Vec<Cell>> = Vec::new();
    for l in out_lines {
        match l {
            Line::Keep(r) => body.push(if is_rule(&r, 60) && r.len() > cols {
                full_rule(&r)
            } else {
                cut(&r)
            }),
            Line::Text(prefix, words) => {
                let space = |like: &Cell| Cell {
                    c: ' ',
                    ..like.clone()
                };
                let mut row = prefix.clone();
                let mut fresh = true;
                for word in words {
                    if !fresh && row.len() + 1 + word.len() > w {
                        body.push(std::mem::take(&mut row));
                        row = prefix
                            .iter()
                            .map(|c| Cell {
                                c: ' ',
                                ..c.clone()
                            })
                            .collect();
                        row.truncate(2);
                        fresh = true;
                    }
                    if !fresh {
                        row.push(space(&word[0]));
                    }
                    row.extend(word);
                    fresh = false;
                }
                body.push(row);
            }
        }
    }
    while body.last().is_some_and(|r| r.is_empty()) {
        body.pop();
    }
    let mut screen: Vec<Vec<Cell>> = if body.len() <= live {
        let mut s = body;
        s.resize(live, Vec::new());
        s
    } else {
        // agy keeps the newest rows.
        body[body.len() - live..].to_vec()
    };
    for r in &rows[live..top] {
        screen.push(cut(r));
    }
    for r in &rows[top..] {
        screen.push(if is_rule(r, 119) {
            full_rule(r)
        } else {
            cut(r)
        });
    }
    screen
}

/// A full redraw of `screen`, as bytes for the emulator.
fn draw(screen: &[Vec<Cell>]) -> Vec<u8> {
    let mut out = String::from("\x1b[H\x1b[2J");
    for (r, row) in screen.iter().enumerate() {
        out.push_str(&format!("\x1b[{};1H", r + 1));
        for c in row {
            out.push_str("\x1b[0");
            if c.b {
                out.push_str(";1");
            }
            if c.u {
                out.push_str(";4");
            }
            if let Some(fg) = &c.fg {
                let v = |i: usize| u8::from_str_radix(&fg[i..i + 2], 16).unwrap();
                out.push_str(&format!(";38;2;{};{};{}", v(1), v(3), v(5)));
            }
            out.push('m');
            out.push(c.c);
        }
        out.push_str("\x1b[0m");
    }
    out.into_bytes()
}

/// `chat-session` at 120 columns until `t` = 20 s (turn 1 streaming), 100
/// columns until 45 s (turn 2), 120 again, then 90 from 94.5 s (turn 3
/// streaming) to the end. Each recorded frame reaches the engine as agy
/// would redraw it at the current width; the chat must come out the same.
#[test]
fn chat_session_survives_resizes() {
    let (data, chunks) = chunks("chat-session");
    let width_at = |t: u64| match t {
        0..=19_999 => 120,
        20_000..=44_999 => 100,
        45_000..=94_499 => 120,
        _ => 90,
    };
    let mut recorded = Emulator::new(120, 40, false);
    let mut e = Engine::new("s", 120, 40, false);
    let mut mirror = ChatMirror::default();
    let mut cols = 120;
    let mut last: Option<Vec<Vec<Run>>> = None;
    let golden: Vec<String> =
        std::fs::read_to_string(fixture_dir("chat-session").join("chat-transcript.txt"))
            .unwrap()
            .split("=== #")
            .map(String::from)
            .collect();
    // Checkpoints inside the narrow stretches: the chat built at that width
    // already holds the finished message, exactly.
    let mut checks = vec![(38_000, 2usize, 100usize), (97_000, 7, 90)];
    let mut now = 0;
    for c in &chunks {
        while now + 10 <= c.t {
            now += 10;
            chat_msgs(e.on_tick(now), &mut mirror);
            if let Some(&(t, id, w)) = checks.first() {
                if now >= t {
                    assert_eq!(cols, w);
                    let chat = transcript(&e.chat().messages());
                    let part = format!("=== #{}", golden[id]);
                    assert!(chat.contains(&part), "at {t} ms, {w} columns:\n{chat}");
                    checks.remove(0);
                }
            }
        }
        now = now.max(c.t);
        recorded.feed(&data[c.off..c.off + c.len]);
        let want = width_at(now);
        let lines = recorded.screen_lines();
        if want == cols && last.as_ref() == Some(&lines) {
            continue;
        }
        if want != cols {
            cols = want;
            e.resize(cols as u16, 40);
        }
        let screen = if cols == 120 {
            lines.iter().map(|r| cells(r)).collect()
        } else {
            relayout(&lines, cols)
        };
        chat_msgs(e.on_output(&draw(&screen), now), &mut mirror);
        last = Some(lines);
    }
    for _ in 0..300 {
        now += 10;
        chat_msgs(e.on_tick(now), &mut mirror);
    }
    assert!(checks.is_empty(), "checkpoints not reached: {checks:?}");
    let chat = e.chat().messages();
    let mirrored: Vec<ChatMessage> = mirror.messages().cloned().collect();
    assert_eq!(mirrored, chat);
    check_chat_session(&chat);
    let want =
        std::fs::read_to_string(fixture_dir("chat-session").join("chat-transcript.txt")).unwrap();
    assert_eq!(transcript(&chat), want);
}

/// The question row has no dot: it is `waiting` while its card is open on
/// screen, and `done` once the card is gone, with the change sent to phones
/// as a `chat_update`.
#[test]
fn a_question_row_waits_while_its_card_is_open() {
    // "5" (Write-in...) is typed at this output offset: the question card is
    // open on the screen before it.
    const CARD_OPEN: usize = 28422;
    let (data, chunks) = chunks("question");
    let mut e = Engine::new("s", 120, 40, false);
    let mut mirror = ChatMirror::default();
    // The question row's status in every chat message the engine sent, in order.
    let mut sent: Vec<(&'static str, ToolStatus)> = Vec::new();
    let feed =
        |out: Vec<Out>, mirror: &mut ChatMirror, sent: &mut Vec<(&'static str, ToolStatus)>| {
            for o in out {
                let Out::Msg(m) = o else { continue };
                let (kind, msgs): (&'static str, Vec<&ChatMessage>) = match &m {
                    LocalMsg::ChatAppend { messages, .. } => ("append", messages.iter().collect()),
                    LocalMsg::ChatUpdate { message, .. } => ("update", vec![message]),
                    _ => ("other", Vec::new()),
                };
                for msg in msgs {
                    if let ChatBody::Tool { name, status, .. } = &msg.body {
                        if name == "Question" {
                            sent.push((kind, *status));
                        }
                    }
                }
                if m.chat_session().is_some() {
                    mirror.apply(&m);
                }
            }
        };
    let question = |chat: Vec<ChatMessage>| -> ToolStatus {
        chat.iter()
            .find_map(|m| match &m.body {
                ChatBody::Tool { name, status, .. } if name == "Question" => Some(*status),
                _ => None,
            })
            .expect("a question row")
    };
    let mut now = 0;
    let mut at_card = None;
    for c in &chunks {
        while now + 10 <= c.t {
            now += 10;
            feed(e.on_tick(now), &mut mirror, &mut sent);
        }
        if c.off >= CARD_OPEN && at_card.is_none() {
            at_card = Some((
                question(e.chat().messages()),
                question(mirror.messages().cloned().collect()),
                sent.len(),
            ));
        }
        now = now.max(c.t);
        feed(
            e.on_output(&data[c.off..c.off + c.len], now),
            &mut mirror,
            &mut sent,
        );
    }
    for _ in 0..300 {
        now += 10;
        feed(e.on_tick(now), &mut mirror, &mut sent);
    }

    let (engine, phone, sent_before) = at_card.expect("the replay reaches the card");
    assert_eq!(
        engine,
        ToolStatus::Waiting,
        "the engine's chat while the card is open"
    );
    assert_eq!(
        phone,
        ToolStatus::Waiting,
        "what phones were sent while the card is open"
    );
    assert_eq!(
        question(e.chat().messages()),
        ToolStatus::Done,
        "the card is gone"
    );
    let mirrored: Vec<ChatMessage> = mirror.messages().cloned().collect();
    assert_eq!(
        mirrored,
        e.chat().messages(),
        "phones rebuild the same chat"
    );
    assert!(
        sent[sent_before..].contains(&("update", ToolStatus::Done)),
        "the card closing goes out as an update: {sent:?}"
    );
}

#[test]
fn every_fixture_transcript() {
    for name in [
        "idle-finished",
        "idle-finished-appleterm",
        "command-approval",
        "command-approval-sync",
        "command-approval-wrapped",
        "idle-interrupted",
        "file-create-approval",
        "question",
        "plan-review",
        "session-exit",
        "trust-prompt",
    ] {
        let chat = checked(name);
        assert_clean(name, &chat);
    }
}
