//! The per-session state machine. It is pure: the caller passes the time in,
//! so the fixture replays and unit tests drive it with recorded timestamps.
//!
//! - Output is fed to the emulator. Bells and OSC 9 texts become hints.
//! - On a tick, once output has been quiet for `SETTLE_MS` (or at least
//!   every `MAX_CLASSIFY_MS` while it streams), the screen is classified and
//!   the differences go out as `state`, `card`, `card_resolved` and
//!   `finished` messages. A new state or card has to stay on screen for
//!   `STABLE_MS` first, which filters agy's in-between frames.
//! - `finished` follows agy's `ready for input` bell once the idle screen is
//!   drawn. Without a bell (notifications off), a working-to-idle change
//!   that stays idle for `FINISH_FALLBACK_MS` counts too.
//! - A `needs tool confirmation` bell with no parsable card after
//!   `UNKNOWN_CARD_MS` produces a card of kind `unknown`, so the phone still
//!   gets a "needs input" notification.
//! - Screens go out at most every `SCREEN_INTERVAL_MS`, and only on change.
//! - The chat view ([`ChatLog`]) reads the screen once output has been quiet
//!   for `CHAT_SETTLE_MS`, and at least every `CHAT_INTERVAL_MS` while it
//!   streams; its changes go out as `chat_append` and `chat_update`.
//! - Phone input becomes a queue of PTY writes, paced so agy sees separate
//!   key events.
//! - Answers name their card (`card_id`) and are applied only while that
//!   card is the open one and nobody has answered it yet. The first answer
//!   marks the card answered at once, before agy redraws, so a second phone
//!   answering the same card gets `card_stale` and types nothing into
//!   whatever agy shows next. An option without `card_id`, or text without
//!   one while a write-in card is open, is refused (`card_required`).

use std::collections::VecDeque;

use crate::card::ParsedCard;
use crate::chat::ChatLog;
use crate::classify::classify;
use crate::emulator::Emulator;
use crate::keys::{encode, encode_text};
use crate::protocol::{Card, CardKind, Input, Key, LocalMsg, SessionState};

pub const SETTLE_MS: u64 = 40;
pub const STABLE_MS: u64 = 100;
pub const MAX_CLASSIFY_MS: u64 = 300;
pub const SCREEN_INTERVAL_MS: u64 = 125;
/// Quiet time before the chat reads a settled frame.
pub const CHAT_SETTLE_MS: u64 = 60;
/// While agy streams, the chat reads the screen at least this often (and at
/// most once per tick otherwise). Fast enough that rows scrolling through
/// are seen before they leave the screen.
pub const CHAT_INTERVAL_MS: u64 = 250;
pub const UNKNOWN_CARD_MS: u64 = 800;
pub const FINISH_FALLBACK_MS: u64 = 1500;
pub const KEY_GAP_MS: u64 = 30;
pub const TEXT_ENTER_GAP_MS: u64 = 80;
pub const WRITE_IN_TIMEOUT_MS: u64 = 2000;
/// How long a card stays answered while agy still shows it. Long enough for
/// agy to react to the answer and the screen to settle; a card still open
/// after that did not take the answer, so it can be answered again.
pub const ANSWER_HOLD_MS: u64 = 3000;

/// Why phone input was refused. No keys were sent.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Rejected {
    /// The input named a card that is no longer the open, unanswered one.
    CardStale,
    /// A card answer without `card_id`: an option, or text while a write-in
    /// card is open.
    CardRequired,
}

impl Rejected {
    /// The protocol error code.
    pub fn code(&self) -> &'static str {
        match self {
            Rejected::CardStale => "card_stale",
            Rejected::CardRequired => "card_required",
        }
    }
}

// Outs live for one call and are consumed at once; boxing the message would
// only add allocations.
#[allow(clippy::large_enum_variant)]
#[derive(Debug, PartialEq)]
pub enum Out {
    /// Bytes for agy's PTY.
    Pty(Vec<u8>),
    /// A message for the daemon.
    Msg(LocalMsg),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Hint {
    NeedsInput,
    Ready,
}

struct Pending {
    ident: (SessionState, Option<String>),
    state: SessionState,
    card: Option<ParsedCard>,
    since: u64,
}

#[derive(Debug)]
enum Action {
    Write(Vec<u8>),
    Pause(u64),
    /// Wait until the write-in box is open; give up (and drop the rest of the
    /// queue) at the deadline, set when the action is first reached.
    WaitAnswerOpen(Option<u64>),
}

pub struct Engine {
    session_id: String,
    emu: Emulator,
    last_output_at: u64,
    dirty: bool,
    last_classified_at: u64,
    state: SessionState,
    seen_main_ui: bool,
    card: Option<Card>,
    card_key: Option<String>,
    parsed: Option<ParsedCard>,
    card_counter: u32,
    hint: Option<(Hint, u64)>,
    pending: Option<Pending>,
    turn_open: bool,
    idle_since: Option<u64>,
    screen_dirty: bool,
    last_screen_at: Option<u64>,
    last_screen: Option<String>,
    actions: VecDeque<Action>,
    actions_ready_at: u64,
    last_write_at: u64,
    /// The card an answer was applied to, and when.
    answered: Option<(String, u64)>,
    chat: ChatLog,
    chat_dirty: bool,
    last_chat_at: Option<u64>,
}

impl Engine {
    pub fn new(session_id: &str, cols: u16, rows: u16, answer_queries: bool) -> Self {
        Engine {
            session_id: session_id.to_string(),
            emu: Emulator::new(cols, rows, answer_queries),
            last_output_at: 0,
            dirty: false,
            last_classified_at: 0,
            state: SessionState::Starting,
            seen_main_ui: false,
            card: None,
            card_key: None,
            parsed: None,
            card_counter: 0,
            hint: None,
            pending: None,
            turn_open: false,
            idle_since: None,
            screen_dirty: false,
            last_screen_at: None,
            last_screen: None,
            actions: VecDeque::new(),
            actions_ready_at: 0,
            last_write_at: 0,
            answered: None,
            chat: ChatLog::new(),
            chat_dirty: false,
            last_chat_at: None,
        }
    }

    pub fn state(&self) -> SessionState {
        self.state
    }

    pub fn card(&self) -> Option<&Card> {
        self.card.as_ref()
    }

    pub fn emulator(&self) -> &Emulator {
        &self.emu
    }

    /// The chat view built so far.
    pub fn chat(&self) -> &ChatLog {
        &self.chat
    }

    /// The whole chat as `chat_snapshot` messages, for a daemon that needs
    /// it again (registration, reconnect).
    pub fn chat_snapshot(&self) -> Vec<LocalMsg> {
        self.chat.snapshot(&self.session_id)
    }

    pub fn on_output(&mut self, bytes: &[u8], now: u64) -> Vec<Out> {
        let r = self.emu.feed(bytes);
        let mut out = Vec::new();
        if !r.replies.is_empty() {
            out.push(Out::Pty(r.replies));
        }
        for text in &r.osc9 {
            let hint = if text.contains("ready for input") {
                Hint::Ready
            } else {
                Hint::NeedsInput
            };
            self.hint = Some((hint, now));
        }
        if r.bells > 0 && r.osc9.is_empty() {
            // A bare bell (a future agy that changed the OSC 9 text, or a
            // terminal setup without it): the screen decides what it meant.
            self.hint = Some((Hint::Ready, now));
        }
        self.dirty = true;
        self.screen_dirty = true;
        self.chat_dirty = true;
        self.last_output_at = now;
        out
    }

    pub fn resize(&mut self, cols: u16, rows: u16) {
        self.emu.resize(cols, rows);
        self.dirty = true;
        self.screen_dirty = true;
        self.chat_dirty = true;
    }

    pub fn on_tick(&mut self, now: u64) -> Vec<Out> {
        let mut out = Vec::new();
        self.emu.flush_sync(false);
        if self.dirty
            && (now.saturating_sub(self.last_output_at) >= SETTLE_MS
                || now.saturating_sub(self.last_classified_at) >= MAX_CLASSIFY_MS)
        {
            self.classify_now(now, &mut out);
        }
        self.commit_pending(now, &mut out);
        if let Some((hint, at)) = self.hint {
            let age = now.saturating_sub(at);
            match hint {
                Hint::NeedsInput if self.card.is_none() && age >= UNKNOWN_CARD_MS => {
                    self.emit_unknown_card(&mut out);
                    self.hint = None;
                }
                Hint::Ready if age >= FINISH_FALLBACK_MS => {
                    // The idle screen never settled (or a card is open): a
                    // ready bell with a card open was a needs-input bell.
                    if self.card.is_none() {
                        self.emit_finished(&mut out);
                    }
                    self.hint = None;
                }
                _ => {}
            }
        }
        if let Some(since) = self.idle_since {
            if self.turn_open
                && now.saturating_sub(since) >= FINISH_FALLBACK_MS
                && self.hint.is_none()
            {
                self.emit_finished(&mut out);
            }
        }
        if self.screen_dirty
            && self
                .last_screen_at
                .is_none_or(|t| now.saturating_sub(t) >= SCREEN_INTERVAL_MS)
        {
            self.screen_dirty = false;
            self.last_screen_at = Some(now);
            let msg = self.screen_msg();
            let json = serde_json::to_string(&msg).expect("screen serialises");
            if self.last_screen.as_deref() != Some(json.as_str()) {
                self.last_screen = Some(json);
                out.push(Out::Msg(msg));
            }
        }
        self.read_chat(now, &mut out);
        self.run_actions(now, &mut out);
        out
    }

    fn read_chat(&mut self, now: u64, out: &mut Vec<Out>) {
        if !(self.chat_dirty || self.chat.wants_retry()) {
            return;
        }
        let settled = now.saturating_sub(self.last_output_at) >= CHAT_SETTLE_MS;
        let due = self
            .last_chat_at
            .is_none_or(|t| now.saturating_sub(t) >= CHAT_INTERVAL_MS);
        if !(settled || due) {
            return;
        }
        self.chat_dirty = false;
        self.last_chat_at = Some(now);
        let (cols, _) = self.emu.size();
        for op in self.chat.observe(&self.emu.screen_lines(), cols, settled) {
            out.push(Out::Msg(op.into_msg(&self.session_id)));
        }
    }

    pub fn screen_msg(&self) -> LocalMsg {
        let (cols, rows) = self.emu.size();
        LocalMsg::Screen {
            session_id: self.session_id.clone(),
            cols,
            rows,
            cursor: self.emu.cursor(),
            alt_screen: self.emu.alt_screen(),
            lines: self.emu.screen_lines(),
        }
    }

    fn set_state(&mut self, state: SessionState, now: u64, out: &mut Vec<Out>) {
        if state == self.state {
            return;
        }
        let prev = self.state;
        self.state = state;
        match state {
            SessionState::Working => {
                self.turn_open = true;
                self.idle_since = None;
            }
            SessionState::Idle if matches!(prev, SessionState::Working | SessionState::Card) => {
                self.idle_since = Some(now);
            }
            SessionState::Interrupted => {
                // Esc ends the turn without a bell, and the working-to-idle
                // fallback does not apply. Denying a tool ("No, cancel") also
                // shows "Interrupted", but agy rings "ready for input" for
                // it, and that bell still counts as finished.
                self.idle_since = None;
            }
            SessionState::Idle => {}
            _ => self.idle_since = None,
        }
        if !matches!(state, SessionState::Starting | SessionState::Unknown) {
            self.seen_main_ui = true;
        }
        out.push(Out::Msg(LocalMsg::State {
            session_id: self.session_id.clone(),
            state,
        }));
    }

    fn resolve_card(&mut self, out: &mut Vec<Out>) {
        self.answered = None;
        if let Some(card) = self.card.take() {
            out.push(Out::Msg(LocalMsg::CardResolved {
                session_id: self.session_id.clone(),
                card_id: card.id,
            }));
        }
        self.card_key = None;
        self.parsed = None;
    }

    fn classify_now(&mut self, now: u64, out: &mut Vec<Out>) {
        self.dirty = false;
        self.last_classified_at = now;
        let (cols, _) = self.emu.size();
        let c = classify(&self.emu.rows_text(), cols as usize);
        let mut state = c.state;
        // "starting" only before agy's UI first appears; a blank screen later
        // (agy leaving the alternate screen on exit) is just unknown.
        if state == SessionState::Unknown && !self.seen_main_ui {
            state = SessionState::Starting;
        } else if state == SessionState::Starting && self.seen_main_ui {
            state = SessionState::Unknown;
        }
        let ident = (state, c.card.as_ref().map(|p| p.key()));
        if ident == (self.state, self.card_key.clone()) {
            // Same state and card: content updates (highlight, typed answer)
            // go out at once.
            self.pending = None;
            self.commit(state, c.card, now, out);
            return;
        }
        // A different state or card must hold for STABLE_MS before it counts:
        // agy draws short-lived in-between frames (a card redrawn once after
        // its answer, `esc to cancel` for a moment before a panel opens).
        match &mut self.pending {
            Some(p) if p.ident == ident => p.card = c.card,
            _ => {
                self.pending = Some(Pending {
                    ident,
                    state,
                    card: c.card,
                    since: now,
                })
            }
        }
    }

    fn commit_pending(&mut self, now: u64, out: &mut Vec<Out>) {
        // Only while the last classification still describes the screen.
        if self.dirty {
            return;
        }
        if let Some(p) = &self.pending {
            if now.saturating_sub(p.since) >= STABLE_MS {
                let p = self.pending.take().expect("pending");
                self.commit(p.state, p.card, now, out);
            }
        }
    }

    fn commit(
        &mut self,
        state: SessionState,
        card: Option<ParsedCard>,
        now: u64,
        out: &mut Vec<Out>,
    ) {
        match card {
            Some(parsed) => {
                let key = parsed.key();
                if self.card_key.as_deref() == Some(key.as_str()) {
                    let id = self.card.as_ref().map(|c| c.id.clone()).unwrap_or_default();
                    let card = parsed.to_card(&id);
                    if self.card.as_ref() != Some(&card) {
                        self.card = Some(card.clone());
                        out.push(Out::Msg(LocalMsg::Card {
                            session_id: self.session_id.clone(),
                            card,
                        }));
                    }
                } else {
                    self.resolve_card(out);
                    self.card_counter += 1;
                    let card = parsed.to_card(&format!("c{}", self.card_counter));
                    self.card = Some(card.clone());
                    self.card_key = Some(key);
                    // The state goes first so the phone shows "card" with it.
                    self.set_state(SessionState::Card, now, out);
                    out.push(Out::Msg(LocalMsg::Card {
                        session_id: self.session_id.clone(),
                        card,
                    }));
                }
                self.parsed = Some(parsed);
                if matches!(self.hint, Some((Hint::NeedsInput, _))) {
                    self.hint = None;
                }
                self.set_state(SessionState::Card, now, out);
            }
            None => {
                let unknown_open = self
                    .card
                    .as_ref()
                    .is_some_and(|c| c.kind == CardKind::Unknown);
                // An unknown card stays until the screen moves to a known state.
                if unknown_open && state == SessionState::Unknown {
                    return;
                }
                self.resolve_card(out);
                self.set_state(state, now, out);
            }
        }
        if let Some((Hint::Ready, _)) = self.hint {
            if self.card.is_none()
                && matches!(
                    self.state,
                    SessionState::Idle | SessionState::Interrupted | SessionState::Unknown
                )
            {
                self.emit_finished(out);
                self.hint = None;
            }
        }
    }

    fn emit_unknown_card(&mut self, out: &mut Vec<Out>) {
        let rows = self.emu.rows_text();
        let mut tail: Vec<String> = rows.into_iter().filter(|r| !r.trim().is_empty()).collect();
        let keep = tail.len().saturating_sub(12);
        tail.drain(..keep);
        self.card_counter += 1;
        let card = Card {
            id: format!("c{}", self.card_counter),
            kind: CardKind::Unknown,
            title: "agy needs input".into(),
            question: "Antigravity CLI needs tool confirmation".into(),
            summary: None,
            detail: tail,
            options: vec![],
            write_in: false,
            answer_open: false,
            answer_text: None,
        };
        self.card = Some(card.clone());
        self.card_key = None;
        self.parsed = None;
        self.answered = None;
        self.state = SessionState::Card;
        out.push(Out::Msg(LocalMsg::State {
            session_id: self.session_id.clone(),
            state: SessionState::Card,
        }));
        out.push(Out::Msg(LocalMsg::Card {
            session_id: self.session_id.clone(),
            card,
        }));
    }

    fn emit_finished(&mut self, out: &mut Vec<Out>) {
        if !self.turn_open {
            return;
        }
        self.turn_open = false;
        self.idle_since = None;
        out.push(Out::Msg(LocalMsg::Finished {
            session_id: self.session_id.clone(),
        }));
    }

    /// Check an answer that names `card_id`: it must be the open card, and
    /// not answered within the last `ANSWER_HOLD_MS`.
    fn check_card(&self, card_id: &str, now: u64) -> Result<(), Rejected> {
        if self.card.as_ref().map(|c| c.id.as_str()) != Some(card_id) {
            return Err(Rejected::CardStale);
        }
        match &self.answered {
            Some((id, at)) if id == card_id && now.saturating_sub(*at) < ANSWER_HOLD_MS => {
                Err(Rejected::CardStale)
            }
            _ => Ok(()),
        }
    }

    /// Queue phone input. The writes go out from `on_tick` (and right away
    /// for the first one). Refused, with nothing written: an option without
    /// a card id, text without one while a write-in card is open, and input
    /// that names a card which is not the open, unanswered one. Keys, and
    /// text while no write-in card is open, are terminal keystrokes and are
    /// not gated.
    pub fn on_input(&mut self, input: Input, now: u64) -> Result<Vec<Out>, Rejected> {
        let write_in_open = self
            .parsed
            .as_ref()
            .is_some_and(|c| c.write_in || c.answer_open);
        match &input {
            Input::Option { card_id: None, .. } => return Err(Rejected::CardRequired),
            Input::Text { card_id: None, .. } if write_in_open => {
                return Err(Rejected::CardRequired)
            }
            _ => {}
        }
        if let Some(card_id) = input.card_id() {
            self.check_card(card_id, now)?;
        }
        let gated = input.card_id().map(str::to_string);
        let mode = self.emu.key_mode();
        match input {
            Input::Key { key } => self.actions.push_back(Action::Write(encode(key, mode))),
            Input::Option { index, .. } => {
                let Some(parsed) = self.parsed.clone() else {
                    return Ok(Vec::new());
                };
                // Choosing the write-in option only opens agy's text box; the
                // text that follows is the answer.
                let opens_write_in = parsed
                    .options
                    .iter()
                    .any(|o| o.index == index && o.write_in);
                if let Some(id) = gated.filter(|_| !opens_write_in) {
                    self.answered = Some((id, now));
                }
                if parsed.numbered && (1..=9).contains(&index) {
                    // agy confirms a digit at once; no Enter.
                    self.actions
                        .push_back(Action::Write(index.to_string().into_bytes()));
                } else {
                    let positions: Vec<u32> = parsed.options.iter().map(|o| o.index).collect();
                    let Some(target) = positions.iter().position(|&i| i == index) else {
                        self.answered = None;
                        return Ok(Vec::new());
                    };
                    let current = parsed
                        .options
                        .iter()
                        .position(|o| o.highlighted)
                        .unwrap_or(0);
                    let key = if target >= current {
                        Key::Down
                    } else {
                        Key::Up
                    };
                    for _ in 0..target.abs_diff(current) {
                        self.actions.push_back(Action::Write(encode(key, mode)));
                    }
                    self.actions
                        .push_back(Action::Write(encode(Key::Enter, mode)));
                }
            }
            Input::Text { text, submit, .. } => {
                if let Some(c) = self.parsed.as_ref().filter(|c| !c.answer_open) {
                    // Typing into a card without its text box open would press
                    // the card's shortcut keys (a digit approves), so open the
                    // write-in box first, or refuse.
                    let Some(opt) = c.options.iter().find(|o| o.write_in) else {
                        return Ok(Vec::new());
                    };
                    self.actions
                        .push_back(Action::Write(opt.index.to_string().into_bytes()));
                    self.actions.push_back(Action::WaitAnswerOpen(None));
                }
                self.actions.push_back(Action::Write(encode_text(
                    &text,
                    self.emu.bracketed_paste(),
                )));
                if submit {
                    self.actions.push_back(Action::Pause(TEXT_ENTER_GAP_MS));
                    self.actions
                        .push_back(Action::Write(encode(Key::Enter, mode)));
                    if let Some(id) = gated {
                        self.answered = Some((id, now));
                    }
                }
            }
        }
        let mut out = Vec::new();
        self.run_actions(now, &mut out);
        Ok(out)
    }

    fn run_actions(&mut self, now: u64, out: &mut Vec<Out>) {
        while now >= self.actions_ready_at {
            let Some(action) = self.actions.pop_front() else {
                break;
            };
            match action {
                Action::Write(bytes) => {
                    out.push(Out::Pty(bytes));
                    self.last_write_at = now;
                    self.actions_ready_at = now + KEY_GAP_MS;
                }
                Action::Pause(ms) => self.actions_ready_at = self.last_write_at + ms,
                Action::WaitAnswerOpen(deadline) => {
                    if self.parsed.as_ref().is_some_and(|c| c.answer_open) {
                        continue;
                    }
                    let deadline = deadline.unwrap_or(now + WRITE_IN_TIMEOUT_MS);
                    if now >= deadline {
                        // Never type free text into a card that did not open
                        // its text box: it could press option digits. The
                        // answer was dropped, so the card is open again.
                        self.actions.clear();
                        self.answered = None;
                        break;
                    }
                    self.actions
                        .push_front(Action::WaitAnswerOpen(Some(deadline)));
                    break;
                }
            }
        }
    }

    /// Pending phone keystrokes (for tests and shutdown).
    pub fn has_pending_input(&self) -> bool {
        !self.actions.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn msgs(out: &[Out]) -> Vec<&LocalMsg> {
        out.iter()
            .filter_map(|o| if let Out::Msg(m) = o { Some(m) } else { None })
            .collect()
    }

    fn idle_frame(body: &str) -> Vec<u8> {
        let rule = "─".repeat(40);
        format!("\x1b[H\x1b[2J{body}\x1b[37;1H{rule}\r\n>\r\n{rule}\r\n? for shortcuts")
            .into_bytes()
    }

    fn working_frame() -> Vec<u8> {
        let rule = "─".repeat(40);
        format!(
            "\x1b[H\x1b[2J\x1b[35;1H⣻  Working...\x1b[37;1H{rule}\r\n>\r\n{rule}\r\nesc to cancel"
        )
        .into_bytes()
    }

    fn run(e: &mut Engine, from: u64, to: u64) -> Vec<Out> {
        let mut out = Vec::new();
        let mut t = from;
        while t <= to {
            out.extend(e.on_tick(t));
            t += 10;
        }
        out
    }

    /// The session events in `out`: screens and chat messages left out.
    fn kinds(out: &[Out]) -> Vec<String> {
        msgs(out)
            .iter()
            .filter(|m| {
                !matches!(
                    m,
                    LocalMsg::Screen { .. }
                        | LocalMsg::ChatAppend { .. }
                        | LocalMsg::ChatUpdate { .. }
                        | LocalMsg::ChatSnapshot { .. }
                )
            })
            .map(|m| match m {
                LocalMsg::State { state, .. } => format!(
                    "state:{}",
                    serde_json::to_value(state).unwrap().as_str().unwrap()
                ),
                other => serde_json::to_value(other).unwrap()["type"]
                    .as_str()
                    .unwrap()
                    .to_string(),
            })
            .collect()
    }

    #[test]
    fn ready_bell_finishes_after_idle_frame() {
        let mut e = Engine::new("s", 40, 40, false);
        let mut out = e.on_output(&idle_frame(""), 0);
        out.extend(run(&mut e, 0, 190));
        out.extend(e.on_output(&working_frame(), 200));
        out.extend(run(&mut e, 200, 690));
        // agy rings before it draws the final frame.
        out.extend(e.on_output(b"\x07\x1b]9;Antigravity CLI is ready for input\x07", 700));
        out.extend(e.on_output(&idle_frame("done"), 701));
        out.extend(run(&mut e, 701, 2800));
        assert_eq!(
            kinds(&out),
            vec!["state:idle", "state:working", "state:idle", "finished"]
        );
    }

    #[test]
    fn blank_screen_after_the_ui_is_not_starting() {
        let mut e = Engine::new("s", 40, 40, false);
        let mut out = e.on_output(&idle_frame(""), 0);
        out.extend(run(&mut e, 0, 300));
        out.extend(e.on_output(b"\x1b[H\x1b[2J", 400));
        out.extend(run(&mut e, 400, 700));
        assert_eq!(kinds(&out), vec!["state:idle", "state:unknown"]);
    }

    #[test]
    fn idle_without_bell_finishes_by_fallback() {
        let mut e = Engine::new("s", 40, 40, false);
        let mut out = e.on_output(&working_frame(), 0);
        out.extend(run(&mut e, 0, 490));
        out.extend(e.on_output(&idle_frame("done"), 500));
        // Output after a long quiet spell is classified at once (500), and
        // idle is committed STABLE_MS later (600).
        out.extend(run(&mut e, 500, 2090));
        assert!(!kinds(&out).contains(&"finished".to_string()));
        out.extend(run(&mut e, 2100, 2300));
        assert_eq!(kinds(&out), vec!["state:working", "state:idle", "finished"]);
    }

    fn interrupted_frame() -> Vec<u8> {
        let rule = "─".repeat(40);
        format!("\x1b[H\x1b[2J\x1b[35;1H  ⎿  Interrupted · What should Antigravity CLI do instead?\x1b[37;1H{rule}\r\n>\r\n{rule}\r\n? for shortcuts").into_bytes()
    }

    #[test]
    fn denied_tool_with_ready_bell_finishes_but_esc_does_not() {
        // "No, cancel": interrupted, with agy's ready bell -> finished.
        let mut e = Engine::new("s", 40, 40, false);
        let mut out = e.on_output(&working_frame(), 0);
        out.extend(run(&mut e, 0, 490));
        out.extend(e.on_output(b"\x07\x1b]9;Antigravity CLI is ready for input\x07", 500));
        out.extend(e.on_output(&interrupted_frame(), 501));
        out.extend(run(&mut e, 501, 3000));
        assert_eq!(
            kinds(&out),
            vec!["state:working", "state:interrupted", "finished"]
        );

        // Esc: interrupted without a bell -> no finished, even much later.
        let mut e = Engine::new("s", 40, 40, false);
        let mut out = e.on_output(&working_frame(), 0);
        out.extend(run(&mut e, 0, 490));
        out.extend(e.on_output(&interrupted_frame(), 500));
        out.extend(run(&mut e, 500, 5000));
        assert_eq!(kinds(&out), vec!["state:working", "state:interrupted"]);
    }

    #[test]
    fn needs_input_bell_without_card_gives_unknown_card() {
        let mut e = Engine::new("s", 40, 40, false);
        let mut out = e.on_output(&working_frame(), 0);
        out.extend(run(&mut e, 0, 190));
        out.extend(e.on_output(
            b"\x07\x1b]9;Antigravity CLI needs tool confirmation\x07strange",
            200,
        ));
        out.extend(run(&mut e, 200, 1100));
        let k = kinds(&out);
        assert_eq!(k, vec!["state:working", "state:card", "card"]);
        let card = msgs(&out)
            .into_iter()
            .find_map(|m| {
                if let LocalMsg::Card { card, .. } = m {
                    Some(card.clone())
                } else {
                    None
                }
            })
            .unwrap();
        assert_eq!(card.kind, CardKind::Unknown);
        // Back to a known screen resolves it.
        out = e.on_output(&idle_frame(""), 1200);
        out.extend(run(&mut e, 1200, 1400));
        assert_eq!(kinds(&out), vec!["card_resolved", "state:idle"]);
    }

    #[test]
    fn screens_are_throttled_and_deduplicated() {
        let mut e = Engine::new("s", 40, 40, false);
        let count = |out: Vec<Out>| {
            msgs(&out)
                .iter()
                .filter(|m| matches!(m, LocalMsg::Screen { .. }))
                .count()
        };
        let mut screens = 0;
        for t in (0..1000).step_by(10) {
            e.on_output(format!("\x1b[H{t}").as_bytes(), t);
            screens += count(e.on_tick(t));
        }
        assert!(
            (7..=8).contains(&screens),
            "at most 8 per second, got {screens}"
        );
        // The last change still goes out once the interval has passed.
        assert_eq!(count(e.on_tick(1200)), 1);
        // Redrawing the same content does not resend it.
        e.on_output(b"\x1b[H990", 2000);
        assert_eq!(count(e.on_tick(2000)), 0);
    }

    #[test]
    fn the_chat_goes_out_as_changes_at_a_bounded_rate() {
        let mut e = Engine::new("s", 40, 40, false);
        let rule = "─".repeat(40);
        let frame = |reply: &str| {
            format!(
                "\x1b[H\x1b[2J\x1b[1;1H\x1b[90m{}\x1b[0m\x1b[2;1H\x1b[1;34m> hi\x1b[0m\x1b[4;1H  {reply}\x1b[37;1H{rule}\x1b[38;1H>\x1b[39;1H{rule}\x1b[40;1H? for shortcuts",
                "─".repeat(20)
            )
            .into_bytes()
        };
        let chat = |out: &[Out]| -> Vec<LocalMsg> {
            msgs(out)
                .into_iter()
                .filter(|m| m.chat_session().is_some())
                .cloned()
                .collect()
        };
        let mut out = e.on_output(&frame("Hello"), 0);
        out.extend(run(&mut e, 0, 200));
        let c = chat(&out);
        assert!(
            matches!(&c[..], [LocalMsg::ChatAppend { session_id, messages }] if session_id == "s" && messages.len() == 2),
            "{c:?}"
        );
        // The reply grows: the same message, updated.
        let mut out = e.on_output(&frame("Hello there"), 300);
        out.extend(run(&mut e, 300, 500));
        let c = chat(&out);
        assert!(
            matches!(&c[..], [LocalMsg::ChatUpdate { message, .. }] if message.id == 2),
            "{c:?}"
        );
        // While output streams (a frame every 10 ms for a second), the chat
        // reads the screen at most every CHAT_INTERVAL_MS.
        let mut out = Vec::new();
        for t in (1000..2000).step_by(10) {
            out.extend(e.on_output(&frame(&format!("Hello there {t}")), t));
            out.extend(e.on_tick(t));
        }
        let n = chat(&out).len() as u64;
        assert!(
            (3..=1000 / CHAT_INTERVAL_MS + 1).contains(&n),
            "{n} chat messages"
        );
        // The last frame is read once output settles.
        let out = run(&mut e, 2000, 2200);
        assert_eq!(chat(&out).len(), 1);
        let snap = e.chat_snapshot();
        assert!(matches!(
            &snap[..],
            [LocalMsg::ChatSnapshot { part: 0, more: false, messages, .. }] if messages.len() == 2
        ));
    }

    #[test]
    fn keys_follow_kitty_mode() {
        let mut e = Engine::new("s", 40, 40, false);
        assert_eq!(
            e.on_input(Input::Key { key: Key::Esc }, 0),
            Ok(vec![Out::Pty(b"\x1b".to_vec())])
        );
        e.on_output(b"\x1b[>5u", 10);
        assert_eq!(
            e.on_input(Input::Key { key: Key::Esc }, 100),
            Ok(vec![Out::Pty(b"\x1b[27u".to_vec())])
        );
    }

    #[test]
    fn text_without_card_types_then_enters() {
        let mut e = Engine::new("s", 40, 40, false);
        let out = e.on_input(
            Input::Text {
                text: "hi".into(),
                submit: true,
                card_id: None,
            },
            0,
        );
        assert_eq!(out, Ok(vec![Out::Pty(b"hi".to_vec())]));
        assert!(e.on_tick(50).iter().all(|o| !matches!(o, Out::Pty(_))));
        let later: Vec<Out> = e
            .on_tick(100)
            .into_iter()
            .filter(|o| matches!(o, Out::Pty(_)))
            .collect();
        assert_eq!(later, vec![Out::Pty(b"\r".to_vec())]);
        assert!(!e.has_pending_input());
    }

    fn card_frame() -> Vec<u8> {
        let rule = "─".repeat(40);
        format!(
            "\x1b[H\x1b[2J\x1b[25;1H● Bash(echo hi)\x1b[27;1HCommand\x1b[28;1H{rule}\x1b[30;1HRequesting permission for:\x1b[31;1H   echo hi\x1b[33;1HRun this command?\x1b[34;1H> 1. Yes, run command\x1b[35;1H  2. No, cancel\x1b[39;1H  ↑/↓ Navigate · tab Amend\x1b[40;1Hesc to cancel"
        )
        .into_bytes()
    }

    fn open_card(e: &mut Engine) -> String {
        e.on_output(&working_frame(), 0);
        run(e, 0, 190);
        e.on_output(&card_frame(), 200);
        run(e, 200, 500);
        e.card().expect("card open").id.clone()
    }

    fn pty(out: &[Out]) -> Vec<u8> {
        out.iter()
            .filter_map(|o| {
                if let Out::Pty(b) = o {
                    Some(b.clone())
                } else {
                    None
                }
            })
            .flatten()
            .collect()
    }

    fn answer(card: &str, index: u32) -> Input {
        Input::Option {
            index,
            card_id: Some(card.into()),
        }
    }

    #[test]
    fn a_card_takes_one_answer() {
        let mut e = Engine::new("s", 40, 40, false);
        let id = open_card(&mut e);
        let first = e.on_input(answer(&id, 2), 600).unwrap();
        assert_eq!(pty(&first), b"2");
        // A second phone, before agy has redrawn: refused, nothing typed.
        assert_eq!(e.on_input(answer(&id, 2), 620), Err(Rejected::CardStale));
        assert_eq!(e.on_input(answer(&id, 1), 650), Err(Rejected::CardStale));
        assert!(!e.has_pending_input());
        // Raw keys are terminal keystrokes and stay ungated.
        assert!(e.on_input(Input::Key { key: Key::Down }, 660).is_ok());
    }

    #[test]
    fn an_answer_for_another_card_is_stale() {
        let mut e = Engine::new("s", 40, 40, false);
        assert_eq!(
            e.on_input(answer("c1", 1), 0),
            Err(Rejected::CardStale),
            "no card open"
        );
        let id = open_card(&mut e);
        assert_eq!(e.on_input(answer("c0", 1), 600), Err(Rejected::CardStale));
        // The card closes (answered at the Mac): its id is stale too.
        e.on_output(&working_frame(), 700);
        run(&mut e, 700, 1000);
        assert!(e.card().is_none());
        assert_eq!(e.on_input(answer(&id, 1), 1100), Err(Rejected::CardStale));
        // Text that names the closed card is refused; free text is not.
        let text = |card_id: Option<String>| Input::Text {
            text: "hi".into(),
            submit: true,
            card_id,
        };
        assert_eq!(e.on_input(text(Some(id)), 1200), Err(Rejected::CardStale));
        assert_eq!(pty(&e.on_input(text(None), 1300).unwrap()), b"hi");
    }

    #[test]
    fn an_answered_card_still_open_later_can_be_answered_again() {
        let mut e = Engine::new("s", 40, 40, false);
        let id = open_card(&mut e);
        e.on_input(answer(&id, 1), 600).unwrap();
        // agy ignored it and still shows the same card after ANSWER_HOLD_MS.
        run(&mut e, 600, 600 + ANSWER_HOLD_MS);
        assert_eq!(e.card().map(|c| c.id.clone()), Some(id.clone()));
        assert_eq!(
            pty(&e.on_input(answer(&id, 1), 700 + ANSWER_HOLD_MS).unwrap()),
            b"1"
        );
    }

    fn question_frame() -> Vec<u8> {
        let rule = "─".repeat(40);
        format!(
            "\x1b[H\x1b[2J\x1b[25;1H? Which colour?\x1b[27;1HQuestion\x1b[28;1H{rule}\x1b[30;1HQuestion 1/1: Which colour?\x1b[32;1H> 1. Blue\x1b[33;1H  2. Write-in...\x1b[39;1H  ↑/↓ Navigate · enter Select · esc Skip\x1b[40;1Hesc to cancel"
        )
        .into_bytes()
    }

    #[test]
    fn card_answers_must_name_their_card() {
        let mut e = Engine::new("s", 40, 40, false);
        // No card open: an option still needs its card.
        assert_eq!(e.on_input(Input::option(1), 0), Err(Rejected::CardRequired));
        let id = open_card(&mut e);
        assert_eq!(
            e.on_input(Input::option(2), 600),
            Err(Rejected::CardRequired)
        );
        assert!(!e.has_pending_input(), "nothing typed");
        // The real answer still works afterwards.
        assert_eq!(pty(&e.on_input(answer(&id, 2), 610).unwrap()), b"2");
    }

    #[test]
    fn write_in_text_must_name_its_card() {
        let mut e = Engine::new("s", 40, 40, false);
        e.on_output(&working_frame(), 0);
        run(&mut e, 0, 190);
        e.on_output(&question_frame(), 200);
        run(&mut e, 200, 500);
        let card = e.card().expect("question open").clone();
        assert!(card.write_in, "{card:?}");
        let text = |card_id: Option<String>| Input::Text {
            text: "Teal".into(),
            submit: true,
            card_id,
        };
        assert_eq!(e.on_input(text(None), 600), Err(Rejected::CardRequired));
        assert!(!e.has_pending_input(), "nothing typed");
        // With its card id it opens the write-in box (that option's digit) first.
        assert_eq!(pty(&e.on_input(text(Some(card.id)), 700).unwrap()), b"2");
    }
}
