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
//! - A panel that holds the keyboard (`/usage`, `/model`) goes out as
//!   `panel` messages while it is open, and as `panel` null when it closes.
//!   Free text waits for a fresh look at the screen: with a panel open it
//!   presses Esc first and types only once agy's input box is back, within
//!   `PANEL_CLOSE_TIMEOUT_MS`; otherwise nothing is typed and the input fails
//!   with `panel_open`. Its outcome comes later, as [`Out::Settled`]. Keys
//!   go straight through, so the phone can scroll or pick in the panel.
//! - Each panel gets an id (`p1`, `p2`, ...), new whenever its key hint row
//!   changes. A `panel_action` names the panel and one of its actions; it
//!   too waits for a fresh look at the screen, and presses the action's key
//!   only while that panel's hint row is still on screen. Otherwise it fails
//!   with `panel_stale` and nothing is typed.

use std::collections::VecDeque;

use crate::card::ParsedCard;
use crate::chat::ChatLog;
use crate::classify::classify;
use crate::emulator::Emulator;
use crate::keys::{encode, encode_panel_key, encode_text};
use crate::protocol::{Card, CardKind, Input, Key, LocalMsg, Panel, SessionState};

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
/// How long free text waits for agy's input box after Esc closed a panel.
/// agy redraws within a few tens of milliseconds.
pub const PANEL_CLOSE_TIMEOUT_MS: u64 = 2000;
/// Free text looks at the screen before it is typed. When the engine wrote
/// keys of its own just before, that look must come after agy redrew for
/// them, or after this long if agy drew nothing (Enter in an empty box).
pub const LOOK_AFTER_WRITE_MS: u64 = 150;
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
    /// card is open. Also free text that found a card open when its turn
    /// came.
    CardRequired,
    /// Free text found a panel holding the keyboard, and the panel did not
    /// close after Esc.
    PanelOpen,
    /// A panel action named a panel that is no longer on screen, or a key
    /// that panel does not list.
    PanelStale,
}

impl Rejected {
    /// The protocol error code.
    pub fn code(&self) -> &'static str {
        match self {
            Rejected::CardStale => "card_stale",
            Rejected::CardRequired => "card_required",
            Rejected::PanelOpen => "panel_open",
            Rejected::PanelStale => "panel_stale",
        }
    }
}

/// Input the engine took.
#[derive(Debug, PartialEq)]
pub struct Accepted {
    pub out: Vec<Out>,
    /// Free text waits for agy's input box (a panel may have to close
    /// first). Its outcome comes as [`Out::Settled`] with this ticket, from a
    /// later `on_tick` or in `out`. `None`: applied now.
    pub ticket: Option<u64>,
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
    /// What became of the input with this ticket ([`Accepted::ticket`]):
    /// typed, or not typed at all because of `error`.
    Settled {
        ticket: u64,
        error: Option<Rejected>,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Hint {
    NeedsInput,
    Ready,
}

/// What a classification is about: a state change, another card, or a
/// panel opening or closing has to hold for `STABLE_MS`.
type Ident = (SessionState, Option<String>, bool);

struct Pending {
    ident: Ident,
    state: SessionState,
    card: Option<ParsedCard>,
    panel: Option<Panel>,
    since: u64,
}

/// The latest classification as it came, before `STABLE_MS`: what free text
/// and panel actions check before they are typed.
#[derive(Clone)]
struct Look {
    state: SessionState,
    /// The key hint row of the panel on screen, if any.
    panel: Option<String>,
}

#[derive(Debug)]
enum Action {
    Write(Vec<u8>),
    Pause(u64),
    /// Wait until the write-in box is open; give up (and drop the rest of the
    /// queue) at the deadline, set when the action is first reached.
    WaitAnswerOpen(Option<u64>),
    /// Free text is next: on a fresh look at the screen, press Esc if a panel
    /// holds the keyboard (then [`Action::WaitPanelClosed`]); drop the input
    /// if a card is open.
    ClosePanel(u64),
    /// Wait for agy's input box after Esc; give up at the deadline.
    WaitPanelClosed(u64, Option<u64>),
    /// A panel action: on a fresh look at the screen, write `bytes` if the
    /// panel with hint row `hint` is still there; otherwise it fails.
    PanelKey {
        ticket: u64,
        hint: String,
        bytes: Vec<u8>,
    },
    /// The input with this ticket was typed.
    Settle(u64),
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
    /// When the engine last wrote phone keys to agy; `None` before the first.
    last_write_at: Option<u64>,
    /// The card an answer was applied to, and when.
    answered: Option<(String, u64)>,
    /// The panel the phones were told about.
    panel: Option<Panel>,
    look: Look,
    next_ticket: u64,
    panel_counter: u32,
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
            last_write_at: None,
            answered: None,
            panel: None,
            look: Look {
                state: SessionState::Starting,
                panel: None,
            },
            next_ticket: 0,
            panel_counter: 0,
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

    /// The panel that holds agy's keyboard, if one does.
    pub fn panel(&self) -> Option<&Panel> {
        self.panel.as_ref()
    }

    /// The `panel` message for the current panel (null when none is open),
    /// for a daemon that needs it again (registration, reconnect).
    pub fn panel_msg(&self) -> LocalMsg {
        LocalMsg::Panel {
            session_id: self.session_id.clone(),
            panel: self.panel.clone(),
        }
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
        self.look = Look {
            state,
            panel: c.panel.as_ref().map(|p| p.hint.clone()),
        };
        let ident = (state, c.card.as_ref().map(|p| p.key()), c.panel.is_some());
        if ident == (self.state, self.card_key.clone(), self.panel.is_some()) {
            // Same state, card and panel: content updates (highlight, typed
            // answer, a panel scrolled) go out at once.
            self.pending = None;
            self.commit(state, c.card, c.panel, now, out);
            return;
        }
        // A different state, card or panel must hold for STABLE_MS before it
        // counts: agy draws short-lived in-between frames (a card redrawn once
        // after its answer, `esc to cancel` for a moment before a panel opens).
        match &mut self.pending {
            Some(p) if p.ident == ident => {
                p.card = c.card;
                p.panel = c.panel;
            }
            _ => {
                self.pending = Some(Pending {
                    ident,
                    state,
                    card: c.card,
                    panel: c.panel,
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
                self.commit(p.state, p.card, p.panel, now, out);
            }
        }
    }

    fn commit(
        &mut self,
        state: SessionState,
        card: Option<ParsedCard>,
        panel: Option<Panel>,
        now: u64,
        out: &mut Vec<Out>,
    ) {
        self.commit_card(state, card, now, out);
        // Same hint row, same panel: it keeps its id. Another one (or the
        // first) gets a new id.
        let panel = panel.map(|mut p| {
            match &self.panel {
                Some(old) if old.hint == p.hint => p.id = old.id.clone(),
                _ => {
                    self.panel_counter += 1;
                    p.id = format!("p{}", self.panel_counter);
                }
            }
            p
        });
        // After the state, so a phone shows "unknown" with the panel.
        if panel != self.panel {
            self.panel = panel;
            out.push(Out::Msg(self.panel_msg()));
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

    fn commit_card(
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
    /// not gated. Free text (no card open) gets a ticket: it is typed only
    /// into agy's input box, after any panel closed (see the module docs).
    pub fn on_input(&mut self, input: Input, now: u64) -> Result<Accepted, Rejected> {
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
        let mut ticket = None;
        match input {
            Input::Key { key } => self.actions.push_back(Action::Write(encode(key, mode))),
            Input::PanelAction { action, panel_id } => {
                // Only a key the open panel lists, and only while it is open.
                let panel = self
                    .panel
                    .as_ref()
                    .filter(|p| p.id == panel_id && p.actions.iter().any(|a| a.id == action))
                    .ok_or(Rejected::PanelStale)?;
                let bytes = encode_panel_key(&action, mode).ok_or(Rejected::PanelStale)?;
                self.next_ticket += 1;
                ticket = Some(self.next_ticket);
                self.actions.push_back(Action::PanelKey {
                    ticket: self.next_ticket,
                    hint: panel.hint.clone(),
                    bytes,
                });
            }
            Input::Option { index, .. } => {
                let Some(parsed) = self.parsed.clone() else {
                    return Ok(Accepted {
                        out: Vec::new(),
                        ticket: None,
                    });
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
                        return Ok(Accepted {
                            out: Vec::new(),
                            ticket: None,
                        });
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
                        return Ok(Accepted {
                            out: Vec::new(),
                            ticket: None,
                        });
                    };
                    self.actions
                        .push_back(Action::Write(opt.index.to_string().into_bytes()));
                    self.actions.push_back(Action::WaitAnswerOpen(None));
                } else if self.parsed.is_none() {
                    // Free text for agy's input box, which a panel may hide.
                    self.next_ticket += 1;
                    ticket = Some(self.next_ticket);
                    self.actions.push_back(Action::ClosePanel(self.next_ticket));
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
                if let Some(t) = ticket {
                    self.actions.push_back(Action::Settle(t));
                }
            }
        }
        let mut out = Vec::new();
        self.run_actions(now, &mut out);
        Ok(Accepted { out, ticket })
    }

    /// Whether the last look at the screen still describes it: nothing came
    /// since, and it came after the keys the engine wrote last (or agy drew
    /// nothing for those for `LOOK_AFTER_WRITE_MS`).
    fn fresh_look(&self, now: u64) -> bool {
        !self.dirty
            && self.last_write_at.is_none_or(|w| {
                self.last_classified_at > w || now.saturating_sub(w) >= LOOK_AFTER_WRITE_MS
            })
    }

    /// Drop every queued action. Inputs still waiting to be typed fail with
    /// `error`, panel actions with `panel_stale`.
    fn drop_actions(&mut self, error: Rejected, out: &mut Vec<Out>) {
        for a in self.actions.drain(..) {
            let (ticket, error) = match a {
                Action::Settle(ticket) => (ticket, error),
                Action::PanelKey { ticket, .. } => (ticket, Rejected::PanelStale),
                _ => continue,
            };
            out.push(Out::Settled {
                ticket,
                error: Some(error),
            });
        }
    }

    fn run_actions(&mut self, now: u64, out: &mut Vec<Out>) {
        while now >= self.actions_ready_at {
            let Some(action) = self.actions.pop_front() else {
                break;
            };
            match action {
                Action::Write(bytes) => {
                    out.push(Out::Pty(bytes));
                    self.last_write_at = Some(now);
                    self.actions_ready_at = now + KEY_GAP_MS;
                    // An input's last key: its outcome goes with it.
                    while let Some(&Action::Settle(ticket)) = self.actions.front() {
                        self.actions.pop_front();
                        out.push(Out::Settled {
                            ticket,
                            error: None,
                        });
                    }
                }
                Action::Pause(ms) => self.actions_ready_at = self.last_write_at.unwrap_or(0) + ms,
                Action::WaitAnswerOpen(deadline) => {
                    if self.parsed.as_ref().is_some_and(|c| c.answer_open) {
                        continue;
                    }
                    let deadline = deadline.unwrap_or(now + WRITE_IN_TIMEOUT_MS);
                    if now >= deadline {
                        // Never type free text into a card that did not open
                        // its text box: it could press option digits. The
                        // answer was dropped, so the card is open again.
                        self.drop_actions(Rejected::CardStale, out);
                        self.answered = None;
                        break;
                    }
                    self.actions
                        .push_front(Action::WaitAnswerOpen(Some(deadline)));
                    break;
                }
                Action::ClosePanel(ticket) => {
                    if !self.fresh_look(now) {
                        self.actions.push_front(Action::ClosePanel(ticket));
                        break;
                    }
                    if self.look.panel.is_some() {
                        out.push(Out::Pty(encode(Key::Esc, self.emu.key_mode())));
                        self.last_write_at = Some(now);
                        self.actions_ready_at = now + KEY_GAP_MS;
                        self.actions
                            .push_front(Action::WaitPanelClosed(ticket, None));
                    } else if self.look.state == SessionState::Card {
                        // A card opened before the text's turn came: a digit
                        // in it would answer the card.
                        self.drop_actions(Rejected::CardRequired, out);
                        break;
                    }
                }
                Action::WaitPanelClosed(ticket, deadline) => {
                    let deadline = deadline.unwrap_or(now + PANEL_CLOSE_TIMEOUT_MS);
                    // A look at the screen since the Esc.
                    let looked = self
                        .last_write_at
                        .is_none_or(|w| self.last_classified_at > w);
                    if self.fresh_look(now) && looked {
                        match (self.look.panel.is_some(), self.look.state) {
                            (
                                false,
                                SessionState::Idle
                                | SessionState::Interrupted
                                | SessionState::Working,
                            ) => continue,
                            (false, SessionState::Card) => {
                                self.drop_actions(Rejected::CardRequired, out);
                                break;
                            }
                            _ => {}
                        }
                    }
                    if now >= deadline {
                        // Never type into a panel: it drops the text, or reads
                        // it as its own keys.
                        self.drop_actions(Rejected::PanelOpen, out);
                        break;
                    }
                    self.actions
                        .push_front(Action::WaitPanelClosed(ticket, Some(deadline)));
                    break;
                }
                Action::PanelKey {
                    ticket,
                    hint,
                    bytes,
                } => {
                    if !self.fresh_look(now) {
                        self.actions.push_front(Action::PanelKey {
                            ticket,
                            hint,
                            bytes,
                        });
                        break;
                    }
                    if self.look.panel.as_deref() == Some(hint.as_str()) {
                        out.push(Out::Pty(bytes));
                        self.last_write_at = Some(now);
                        self.actions_ready_at = now + KEY_GAP_MS;
                        out.push(Out::Settled {
                            ticket,
                            error: None,
                        });
                    } else {
                        // The panel closed or changed since the phone saw
                        // it: the key would land somewhere else.
                        out.push(Out::Settled {
                            ticket,
                            error: Some(Rejected::PanelStale),
                        });
                    }
                }
                Action::Settle(ticket) => out.push(Out::Settled {
                    ticket,
                    error: None,
                }),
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
            e.on_input(Input::Key { key: Key::Esc }, 0).map(|a| a.out),
            Ok(vec![Out::Pty(b"\x1b".to_vec())])
        );
        e.on_output(b"\x1b[>5u", 10);
        assert_eq!(
            e.on_input(Input::Key { key: Key::Esc }, 100).map(|a| a.out),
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
        assert_eq!(
            out,
            Ok(Accepted {
                out: vec![Out::Pty(b"hi".to_vec())],
                ticket: Some(1)
            })
        );
        assert!(e.on_tick(50).iter().all(|o| !matches!(o, Out::Pty(_))));
        // Enter, then the outcome: typed.
        let later: Vec<Out> = e
            .on_tick(100)
            .into_iter()
            .filter(|o| !matches!(o, Out::Msg(_)))
            .collect();
        assert_eq!(
            later,
            vec![
                Out::Pty(b"\r".to_vec()),
                Out::Settled {
                    ticket: 1,
                    error: None
                }
            ]
        );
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
        assert_eq!((pty(&first.out), first.ticket), (b"2".to_vec(), None));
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
        assert_eq!(pty(&e.on_input(text(None), 1300).unwrap().out), b"hi");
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
            pty(&e
                .on_input(answer(&id, 1), 700 + ANSWER_HOLD_MS)
                .unwrap()
                .out),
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
        assert_eq!(pty(&e.on_input(answer(&id, 2), 610).unwrap().out), b"2");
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
        assert_eq!(
            pty(&e.on_input(text(Some(card.id)), 700).unwrap().out),
            b"2"
        );
    }

    /// A quota panel like `/usage` under the empty input box, 40 columns,
    /// hand-made: `bar` is the bar row, `lines` the scroll position.
    fn panel_frame(bar: &str, lines: &str) -> Vec<u8> {
        let rule = "─".repeat(40);
        let status = format!("{}auto · Model · high", " ".repeat(21));
        format!(
            "\x1b[H\x1b[2J\x1b[3;1H{rule}\x1b[4;1H>\x1b[5;1H{rule}\x1b[6;1H└ Models & Quota\x1b[8;1H  Account: user1@example.com\x1b[10;1H  Weekly Limit Remaining\x1b[11;1H{bar}\x1b[37;1H  {lines}\x1b[39;1H  ↑/↓ Scroll · pgup/pgdown Page · esc Close\x1b[40;1H{status}"
        )
        .into_bytes()
    }

    fn usage(e: &mut Engine, at: u64) -> Vec<Out> {
        let mut out = e.on_output(
            &panel_frame("    [███░░░░░░░] 30.00%", "(1–5 of 9 lines)"),
            at,
        );
        out.extend(run(e, at, at + 300));
        out
    }

    fn panels(out: &[Out]) -> Vec<Option<Panel>> {
        msgs(out)
            .into_iter()
            .filter_map(|m| match m {
                LocalMsg::Panel { panel, .. } => Some(panel.clone()),
                _ => None,
            })
            .collect()
    }

    fn settled(out: &[Out]) -> Vec<(u64, Option<Rejected>)> {
        out.iter()
            .filter_map(|o| match o {
                Out::Settled { ticket, error } => Some((*ticket, *error)),
                _ => None,
            })
            .collect()
    }

    fn free_text(text: &str) -> Input {
        Input::Text {
            text: text.into(),
            submit: true,
            card_id: None,
        }
    }

    #[test]
    fn a_panel_goes_out_while_it_is_open() {
        let mut e = Engine::new("s", 40, 40, false);
        let mut out = e.on_output(&idle_frame(""), 0);
        out.extend(run(&mut e, 0, 300));
        out.extend(usage(&mut e, 400));
        // The state first, so a phone shows "unknown" with the panel.
        assert_eq!(kinds(&out), ["state:idle", "state:unknown", "panel"]);
        let p = panels(&out);
        assert_eq!(p.len(), 1, "{p:?}");
        let panel = p[0].clone().expect("open");
        assert_eq!(panel.title, "Models & Quota");
        assert_eq!(panel.rows[0], "  Account: user1@example.com");
        assert_eq!(
            panel.scroll.map(|s| (s.first, s.last, s.total)),
            Some((1, 5, 9))
        );
        assert_eq!(e.panel(), Some(&panel));
        assert_eq!(e.state(), SessionState::Unknown);
        // Scrolled: the change goes out at once, the state stays.
        let mut out = e.on_output(&panel_frame("    Refreshes in 2d", "(5–9 of 9 lines)"), 800);
        out.extend(run(&mut e, 800, 900));
        let p = panels(&out);
        assert_eq!(p.len(), 1);
        assert_eq!(p[0].as_ref().unwrap().scroll.unwrap().first, 5);
        assert!(
            kinds(&out).iter().all(|k| k == "panel"),
            "{:?}",
            kinds(&out)
        );
        // Closed: null, and idle again.
        let mut out = e.on_output(&idle_frame(""), 1000);
        out.extend(run(&mut e, 1000, 1300));
        assert_eq!(panels(&out), [None]);
        assert!(kinds(&out).contains(&"state:idle".to_string()));
        assert_eq!(
            e.panel_msg(),
            LocalMsg::Panel {
                session_id: "s".into(),
                panel: None
            }
        );
    }

    #[test]
    fn text_closes_a_panel_first_then_types() {
        let mut e = Engine::new("s", 40, 40, false);
        e.on_output(b"\x1b[>5u", 0); // agy's kitty flags: Esc is CSI 27 u
        e.on_output(&idle_frame(""), 0);
        run(&mut e, 0, 300);
        usage(&mut e, 400);
        assert!(e.panel().is_some());
        let a = e.on_input(free_text("hello"), 1000).unwrap();
        let ticket = a.ticket.expect("waits for the input box");
        // Esc only: nothing lands in the panel.
        assert_eq!(pty(&a.out), b"\x1b[27u");
        assert!(settled(&a.out).is_empty());
        let mut out = run(&mut e, 1000, 1100);
        assert!(pty(&out).is_empty(), "nothing typed while the panel shows");
        // agy closes it; the text goes into the box once that is drawn.
        out.extend(e.on_output(&idle_frame(""), 1110));
        out.extend(run(&mut e, 1110, 1500));
        assert_eq!(pty(&out), b"hello\r");
        assert_eq!(settled(&out), [(ticket, None)]);
        assert!(!e.has_pending_input());
    }

    #[test]
    fn text_is_dropped_when_the_panel_stays_open() {
        let mut e = Engine::new("s", 40, 40, false);
        e.on_output(&idle_frame(""), 0);
        run(&mut e, 0, 300);
        usage(&mut e, 400);
        let a = e.on_input(free_text("hello"), 1000).unwrap();
        assert_eq!(pty(&a.out), b"\x1b");
        // A second message queued behind it fails with it.
        let b = e.on_input(free_text("again"), 1010).unwrap();
        assert!(b.out.is_empty());
        // agy redraws the same panel and never closes it.
        let mut out = e.on_output(
            &panel_frame("    [███░░░░░░░] 30.00%", "(1–5 of 9 lines)"),
            1050,
        );
        out.extend(run(&mut e, 1050, 1000 + PANEL_CLOSE_TIMEOUT_MS + 100));
        assert!(pty(&out).is_empty(), "nothing typed: {:?}", pty(&out));
        assert_eq!(
            settled(&out),
            [
                (a.ticket.unwrap(), Some(Rejected::PanelOpen)),
                (b.ticket.unwrap(), Some(Rejected::PanelOpen))
            ]
        );
        assert_eq!(Rejected::PanelOpen.code(), "panel_open");
        assert!(!e.has_pending_input());
    }

    #[test]
    fn keys_go_straight_to_a_panel() {
        let mut e = Engine::new("s", 40, 40, false);
        e.on_output(&idle_frame(""), 0);
        run(&mut e, 0, 300);
        usage(&mut e, 400);
        for (i, (key, bytes)) in [
            (Key::Down, b"\x1b[B".to_vec()),
            (Key::PageDown, b"\x1b[6~".to_vec()),
            (Key::Esc, b"\x1b".to_vec()),
        ]
        .into_iter()
        .enumerate()
        {
            let at = 1000 + 200 * i as u64;
            let a = e.on_input(Input::Key { key }, at).unwrap();
            assert_eq!((pty(&a.out), a.ticket), (bytes, None));
            run(&mut e, at, at + 100);
        }
    }

    #[test]
    fn text_after_a_command_that_opens_a_panel_waits_for_it() {
        // "/usage", then a message right behind it: the second looks at the
        // screen agy drew for the first one's Enter, sees the panel, and
        // closes it first.
        let mut e = Engine::new("s", 40, 40, false);
        e.on_output(&idle_frame(""), 0);
        run(&mut e, 0, 300);
        let a = e.on_input(free_text("/usage "), 1000).unwrap();
        assert_eq!(pty(&a.out), b"/usage ");
        let b = e.on_input(free_text("hello"), 1010).unwrap();
        let mut out = run(&mut e, 1010, 1080);
        assert_eq!(pty(&out), b"\r", "the first one's Enter");
        assert_eq!(settled(&out), [(a.ticket.unwrap(), None)]);
        // agy opens the panel 20 ms later.
        let mut out2 = e.on_output(
            &panel_frame("    [███░░░░░░░] 30.00%", "(1–5 of 9 lines)"),
            1100,
        );
        out2.extend(run(&mut e, 1100, 1300));
        assert_eq!(pty(&out2), b"\x1b", "Esc, not the text");
        out.clear();
        out.extend(e.on_output(&idle_frame(""), 1310));
        out.extend(run(&mut e, 1310, 1600));
        assert_eq!(pty(&out), b"hello\r");
        assert_eq!(settled(&out), [(b.ticket.unwrap(), None)]);
    }

    #[test]
    fn text_that_finds_a_card_is_not_typed() {
        // A card opened between the input and its turn: the text is not
        // typed into it (a digit would answer it).
        let mut e = Engine::new("s", 40, 40, false);
        e.on_output(&working_frame(), 0);
        run(&mut e, 0, 300);
        e.on_output(&card_frame(), 400);
        // Not settled yet: the text waits for a look at the new screen.
        let a = e.on_input(free_text("2"), 410).unwrap();
        assert!(a.out.is_empty());
        let out = run(&mut e, 410, 800);
        assert!(pty(&out).is_empty());
        assert_eq!(
            settled(&out),
            [(a.ticket.unwrap(), Some(Rejected::CardRequired))]
        );
    }

    const REVIEW_HINT: &str = "Keyboard: ↑/↓ Navigate  y/n Approve/reject  shift+a Approve all  p Preview  ctrl+g open in editor  esc Done";

    /// A 120-column screen: the empty input box, then `body` rows and the
    /// key hint `hint` over agy's status line. Without a hint, the idle box.
    fn wide_frame(body: &[&str], hint: Option<&str>) -> Vec<u8> {
        let rule = "─".repeat(120);
        let status = format!("{}auto · Model · high", " ".repeat(100));
        let mut s = format!(
            "\x1b[H\x1b[2J\x1b[2;1H  An earlier reply.\x1b[31;1H{rule}\x1b[32;1H>\x1b[33;1H{rule}"
        );
        match hint {
            Some(hint) => {
                for (i, row) in body.iter().enumerate() {
                    s.push_str(&format!("\x1b[{};1H{row}", 34 + i));
                }
                s.push_str(&format!("\x1b[38;1H{hint}\x1b[40;1H{status}"));
            }
            None => s.push_str(&format!("\x1b[34;1H? for shortcuts{}", &status[15..])),
        }
        s.into_bytes()
    }

    fn review(item: &str) -> Vec<u8> {
        wide_frame(
            &[
                "Action required (2 left)",
                &format!("› □ new {item}   open  approve reject"),
            ],
            Some(REVIEW_HINT),
        )
    }

    fn panel_action(action: &str, panel_id: &str) -> Input {
        Input::PanelAction {
            action: action.into(),
            panel_id: panel_id.into(),
        }
    }

    /// An engine at 120 columns with the review panel open.
    fn reviewing() -> Engine {
        let mut e = Engine::new("s", 120, 40, false);
        e.on_output(b"\x1b[>5u", 0); // agy's kitty flags
        e.on_output(&wide_frame(&[], None), 0);
        run(&mut e, 0, 300);
        e.on_output(&review("plan.md"), 400);
        run(&mut e, 400, 700);
        e
    }

    #[test]
    fn a_panel_lists_its_actions_under_an_id() {
        let e = reviewing();
        let p = e.panel().expect("review open");
        assert_eq!(p.id, "p1");
        let ids: Vec<&str> = p.actions.iter().map(|a| a.id.as_str()).collect();
        assert_eq!(ids, ["y", "n", "shift+a", "p"]);
        assert_eq!(p.actions[1].label, "Reject");
        assert_eq!(p.close_label.as_deref(), Some("Done"));
    }

    #[test]
    fn panel_actions_press_their_keys() {
        let mut e = reviewing();
        let a = e.on_input(panel_action("y", "p1"), 1000).unwrap();
        let ticket = a.ticket.expect("answered once typed");
        assert_eq!(pty(&a.out), b"y");
        assert_eq!(settled(&a.out), [(ticket, None)]);
        // The next one waits for agy's redraw after the first: the review
        // moved to its next item, the hint row is the same.
        let b = e.on_input(panel_action("n", "p1"), 1010).unwrap();
        assert!(pty(&b.out).is_empty());
        let mut out = e.on_output(&review("notes.md"), 1030);
        out.extend(run(&mut e, 1030, 1300));
        assert_eq!(pty(&out), b"n");
        assert_eq!(settled(&out), [(b.ticket.unwrap(), None)]);
        assert_eq!(e.panel().unwrap().id, "p1", "same hint row, same panel");
        // shift+a is the capital letter, p itself.
        for (at, (action, bytes)) in [("shift+a", b"A"), ("p", b"p")].into_iter().enumerate() {
            let now = 2000 + 500 * at as u64;
            let a = e.on_input(panel_action(action, "p1"), now).unwrap();
            let out = run(&mut e, now, now + 200);
            let mut typed = pty(&a.out);
            typed.extend(pty(&out));
            assert_eq!(typed, bytes, "{action}");
        }
    }

    #[test]
    fn enter_selects_in_a_picker() {
        let mut e = Engine::new("s", 120, 40, false);
        e.on_output(&wide_frame(&[], None), 0);
        run(&mut e, 0, 300);
        let hint = "Keyboard: ↑/↓ Navigate  ←/→ Effort  enter Select  esc Go Back";
        e.on_output(
            &wide_frame(&["Switch Model", "> Model One", "  Model Two"], Some(hint)),
            400,
        );
        run(&mut e, 400, 700);
        let p = e.panel().unwrap().clone();
        assert_eq!(
            p.actions
                .iter()
                .map(|a| (a.id.as_str(), a.label.as_str()))
                .collect::<Vec<_>>(),
            [("enter", "Select")]
        );
        assert_eq!(p.close_label.as_deref(), Some("Go Back"));
        let a = e.on_input(panel_action("enter", &p.id), 1000).unwrap();
        assert_eq!(pty(&a.out), b"\r");
    }

    #[test]
    fn a_stale_panel_action_types_nothing() {
        // No panel open.
        let mut idle = Engine::new("s", 120, 40, false);
        idle.on_output(&wide_frame(&[], None), 0);
        run(&mut idle, 0, 300);
        assert_eq!(
            idle.on_input(panel_action("y", "p1"), 400),
            Err(Rejected::PanelStale)
        );
        assert_eq!(Rejected::PanelStale.code(), "panel_stale");

        let mut e = reviewing();
        // Another panel's id, a key this panel does not list, Esc, a ctrl key.
        for (action, id) in [
            ("y", "p2"),
            ("z", "p1"),
            ("esc", "p1"),
            ("ctrl+g", "p1"),
            ("enter", "p1"),
        ] {
            assert_eq!(
                e.on_input(panel_action(action, id), 1000),
                Err(Rejected::PanelStale),
                "{action} {id}"
            );
        }
        assert!(!e.has_pending_input());

        // The panel closes before the action's turn: it fails, nothing typed.
        e.on_output(&wide_frame(&[], None), 1100);
        let a = e.on_input(panel_action("y", "p1"), 1105).unwrap();
        assert!(a.out.is_empty(), "waits for a look at the new screen");
        let out = run(&mut e, 1105, 1400);
        assert!(pty(&out).is_empty(), "{:?}", pty(&out));
        assert_eq!(
            settled(&out),
            [(a.ticket.unwrap(), Some(Rejected::PanelStale))]
        );
        // And once it is gone, the id is refused at once.
        assert_eq!(
            e.on_input(panel_action("y", "p1"), 1500),
            Err(Rejected::PanelStale)
        );
    }

    #[test]
    fn another_hint_row_is_another_panel() {
        let mut e = reviewing();
        // The same keys behind another hint row (the review's last item):
        // a new id, and the old one no longer counts.
        let other = REVIEW_HINT.replace("  shift+a Approve all", "");
        e.on_output(
            &wide_frame(
                &["Action required (1 left)", "› □ new plan.md"],
                Some(&other),
            ),
            1000,
        );
        run(&mut e, 1000, 1300);
        assert_eq!(e.panel().unwrap().id, "p2");
        assert_eq!(
            e.on_input(panel_action("y", "p1"), 1400),
            Err(Rejected::PanelStale)
        );
        assert_eq!(
            e.on_input(panel_action("shift+a", "p2"), 1400),
            Err(Rejected::PanelStale)
        );
        assert_eq!(
            pty(&e.on_input(panel_action("y", "p2"), 1400).unwrap().out),
            b"y"
        );
    }

    #[test]
    fn text_still_closes_the_review_first() {
        // A "y" typed in the reply box is a message, not an approval: Esc
        // first, as with any panel.
        let mut e = reviewing();
        let a = e.on_input(free_text("y"), 1000).unwrap();
        assert_eq!(pty(&a.out), b"\x1b[27u");
    }
}
