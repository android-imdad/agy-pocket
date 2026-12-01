//! Wire types for protocol v1 (see `protocol/PROTOCOL.md`).

use serde::{Deserialize, Serialize};

pub const PROTOCOL_VERSION: u32 = 1;

/// Optional protocol parts the daemon speaks, listed in `welcome`: the chat
/// view, panels (and the page keys), and agy's slash commands.
pub const FEATURES: &[&str] = &["chat", "panel", "commands"];

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[serde(rename_all = "snake_case")]
pub enum SessionState {
    Starting,
    Idle,
    Working,
    Card,
    Interrupted,
    ExitPending,
    Unknown,
}

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[serde(rename_all = "snake_case")]
pub enum CardKind {
    Command,
    File,
    Question,
    Trust,
    Approval,
    Unknown,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct CardOption {
    pub index: u32,
    pub label: String,
    pub highlighted: bool,
    pub write_in: bool,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct Card {
    pub id: String,
    pub kind: CardKind,
    pub title: String,
    pub question: String,
    /// What the card is about in one line: the command, the file path, the
    /// question, or the folder (trust). Phones show it as the headline.
    #[serde(default)]
    pub summary: Option<String>,
    pub detail: Vec<String>,
    pub options: Vec<CardOption>,
    pub write_in: bool,
    pub answer_open: bool,
    pub answer_text: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct SessionInfo {
    pub id: String,
    pub cwd: String,
    pub project: String,
    pub started_at: u64,
    pub state: SessionState,
    pub card: Option<Card>,
}

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq)]
#[serde(rename_all = "kebab-case")]
pub enum Key {
    Enter,
    Esc,
    Up,
    Down,
    Left,
    Right,
    Tab,
    ShiftTab,
    Backspace,
    CtrlC,
    /// Page Up and Page Down: they scroll a panel that says
    /// `pgup/pgdown Page` (`/usage`). Phones send them only to a daemon that
    /// lists `panel` in its features.
    PageUp,
    PageDown,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum Input {
    /// Answer an option. `card_id` names the card it answers and is
    /// required: the wrapper applies the answer only while that card is
    /// still the open, unanswered one, and refuses it without the id.
    Option {
        index: u32,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        card_id: Option<String>,
    },
    /// Type text (and Enter when `submit`). Text that answers a write-in
    /// box needs `card_id` and is gated like an option; text while no
    /// write-in card is open goes to agy as typed.
    Text {
        text: String,
        submit: bool,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        card_id: Option<String>,
    },
    Key {
        key: Key,
    },
    /// Press one of the open panel's keys (`action` is one of its
    /// `actions`). Applied only while that panel (`panel_id`) is still the
    /// one on screen. Phones send it only to a daemon with the `panel`
    /// feature.
    PanelAction {
        action: String,
        panel_id: String,
    },
}

impl Input {
    /// An option without a card id, which the daemon and the wrapper refuse
    /// (`card_required`). Tests use it.
    pub fn option(index: u32) -> Input {
        Input::Option {
            index,
            card_id: None,
        }
    }

    /// The card this input answers, if it names one.
    pub fn card_id(&self) -> Option<&str> {
        match self {
            Input::Option { card_id, .. } | Input::Text { card_id, .. } => card_id.as_deref(),
            Input::Key { .. } | Input::PanelAction { .. } => None,
        }
    }
}

fn is_false(b: &bool) -> bool {
    !*b
}

/// One run of identically styled cells in a screen row.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq, Default)]
pub struct Run {
    pub t: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fg: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bg: Option<String>,
    #[serde(default, skip_serializing_if = "is_false")]
    pub b: bool,
    #[serde(default, skip_serializing_if = "is_false")]
    pub d: bool,
    #[serde(default, skip_serializing_if = "is_false")]
    pub i: bool,
    #[serde(default, skip_serializing_if = "is_false")]
    pub u: bool,
    #[serde(default, skip_serializing_if = "is_false")]
    pub inv: bool,
}

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq)]
pub struct Cursor {
    pub row: u16,
    pub col: u16,
    pub visible: bool,
}

/// What the dot in front of a tool row says.
#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[serde(rename_all = "snake_case")]
pub enum ToolStatus {
    /// `○`: the tool is running.
    Running,
    /// A yellow `●`: agy waits for an answer to a card about this tool.
    Waiting,
    /// A green `●` (or any colour not listed here).
    Done,
    /// A grey `●`: declined or interrupted.
    Cancelled,
    /// A red `●`.
    Failed,
}

/// One entry of the chat view. See `protocol/PROTOCOL.md`, "Chat view".
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum ChatBody {
    /// A prompt, slash command or answer the user typed. Plain text.
    User { text: String },
    /// agy's reply, in the Markdown subset of PROTOCOL.md.
    Agent { text: String },
    /// A tool row: `● Name(args)`. `output` holds the rows agy drew under
    /// it, and is empty while agy shows the output collapsed.
    Tool {
        name: String,
        args: String,
        status: ToolStatus,
        output: Vec<String>,
    },
    /// A `⎿` line, `[Rejected] ...` and other short status lines. Plain text.
    Notice { text: String },
    /// Lines went by on the screen between two looks: something is missing.
    Gap,
    /// The conversation was cleared (`/clear`); a new one starts below.
    Divider,
}

/// A panel that holds agy's keyboard: a view under the input box (or in its
/// place) that takes the keys until Esc closes it, such as `/usage`, the
/// `/model` picker or the `/artifact` review. Its rows as plain text.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct Panel {
    /// Names this panel in a `panel_action`. It changes when agy's key hint
    /// row changes (another panel, or other keys), and stays while the
    /// panel only scrolls or moves its highlight.
    #[serde(default)]
    pub id: String,
    /// The panel's first row (`Models & Quota`, `Switch Model`), without
    /// agy's `└ ` mark. Empty when the first row is not a title.
    pub title: String,
    /// The rows under the title, trailing spaces trimmed, blank rows kept
    /// between them. A `(1–27 of 30 lines)` row becomes `scroll`.
    pub rows: Vec<String>,
    /// agy's key hint row (`↑/↓ Scroll · ... · esc Close`).
    pub hint: String,
    /// The panel shows part of a longer text.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub scroll: Option<PanelScroll>,
    /// The panel's own keys from its hint row, in agy's order (`y`
    /// Approve, `n` Reject). A phone sends one as a `panel_action`.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub actions: Vec<PanelAction>,
    /// What Esc does in this panel, as the hint row says it (`Close`,
    /// `Done`, `Go Back`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub close_label: Option<String>,
}

/// One of a panel's keys: `id` is agy's name for the key (`y`, `shift+a`,
/// `enter`), `label` what the hint row says it does.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct PanelAction {
    pub id: String,
    pub label: String,
}

/// `(1–27 of 30 lines)`: lines 1 to 27 of 30 are on screen.
#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq)]
pub struct PanelScroll {
    pub first: u32,
    pub last: u32,
    pub total: u32,
}

/// One of agy's built-in slash commands, for the phone's `/` list.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct SlashCommand {
    /// The command without its slash (`usage`).
    pub name: String,
    /// Other names agy accepts for it (`quota`), without the slash.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub aliases: Vec<String>,
    pub description: String,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct ChatMessage {
    /// Increases through the session; never reused.
    pub id: u64,
    #[serde(flatten)]
    pub body: ChatBody,
    /// The Mac dropped the start of this message to keep it under the size
    /// limit.
    #[serde(default, skip_serializing_if = "is_false")]
    pub trimmed: bool,
}

impl ChatMessage {
    /// Bytes of text in the message, for the size limits.
    pub fn text_len(&self) -> usize {
        match &self.body {
            ChatBody::User { text } | ChatBody::Agent { text } | ChatBody::Notice { text } => {
                text.len()
            }
            ChatBody::Tool {
                name, args, output, ..
            } => name.len() + args.len() + output.iter().map(|l| l.len() + 1).sum::<usize>(),
            ChatBody::Gap | ChatBody::Divider => 0,
        }
    }
}

/// Messages on the local Unix-socket link (wrapper or CLI to daemon, and back).
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum LocalMsg {
    WrapperHello {
        v: u32,
        session: SessionInfo,
        /// The wrapper registered this session before, with a daemon that went
        /// away; `session` holds its current state and card.
        #[serde(default, skip_serializing_if = "is_false")]
        resumed: bool,
    },
    /// Daemon to phone: a wrapper registered this session.
    SessionStarted {
        session: SessionInfo,
        /// A running session registered again after a daemon restart.
        #[serde(default, skip_serializing_if = "is_false")]
        resumed: bool,
    },
    State {
        session_id: String,
        state: SessionState,
    },
    Card {
        session_id: String,
        card: Card,
    },
    CardResolved {
        session_id: String,
        card_id: String,
    },
    Finished {
        session_id: String,
    },
    Screen {
        session_id: String,
        cols: u16,
        rows: u16,
        cursor: Cursor,
        alt_screen: bool,
        lines: Vec<Vec<Run>>,
    },
    SessionEnded {
        session_id: String,
        exit_code: Option<i32>,
    },
    /// The whole chat, oldest first, in one or more parts. Part 0 replaces
    /// what the receiver had; later parts add to it; `more` says another
    /// part follows.
    ChatSnapshot {
        session_id: String,
        part: u32,
        more: bool,
        /// Older messages were dropped to stay under the session limits.
        trimmed: bool,
        messages: Vec<ChatMessage>,
    },
    /// New messages at the end of the chat.
    ChatAppend {
        session_id: String,
        messages: Vec<ChatMessage>,
    },
    /// A message changed (a reply still streaming, a tool that finished).
    /// It replaces the message with the same `id`.
    ChatUpdate {
        session_id: String,
        message: ChatMessage,
    },
    /// A panel holds agy's keyboard (`panel`), its content changed, or it
    /// closed (`panel` null). Not queued, like screens.
    Panel {
        session_id: String,
        #[serde(default)]
        panel: Option<Panel>,
    },
    /// Daemon to wrapper: phone input for this session. With `req`, the
    /// wrapper answers with `input_result`.
    Input {
        input: Input,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        req: Option<u64>,
    },
    /// Wrapper to daemon: what became of the input with this `req`. `error`
    /// is `card_stale` when it named a card that is no longer the open,
    /// unanswered one (no keys were sent).
    InputResult {
        req: u64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        error: Option<String>,
    },
    /// CLI to daemon.
    Control {
        cmd: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        device_id: Option<String>,
    },
    PairPayload {
        uri: String,
        expires_at: u64,
    },
    Status {
        mac_name: String,
        port: u16,
        sessions: Vec<serde_json::Value>,
        devices: Vec<serde_json::Value>,
    },
    Ok,
    Error {
        code: String,
        message: String,
    },
}

impl LocalMsg {
    /// The session of a chat-view message (`chat_snapshot`, `chat_append`,
    /// `chat_update`); `None` for any other message.
    pub fn chat_session(&self) -> Option<&str> {
        match self {
            LocalMsg::ChatSnapshot { session_id, .. }
            | LocalMsg::ChatAppend { session_id, .. }
            | LocalMsg::ChatUpdate { session_id, .. } => Some(session_id),
            _ => None,
        }
    }

    /// True for the session events the daemon fans out with a `seq`.
    pub fn is_queued_event(&self) -> bool {
        matches!(
            self,
            LocalMsg::SessionStarted { .. }
                | LocalMsg::State { .. }
                | LocalMsg::Card { .. }
                | LocalMsg::CardResolved { .. }
                | LocalMsg::Finished { .. }
                | LocalMsg::SessionEnded { .. }
        )
    }
}

/// Phone to daemon messages.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum PhoneMsg {
    Pair {
        v: u32,
        token: String,
        device_name: String,
    },
    Hello {
        v: u32,
        device_id: String,
        secret: String,
        #[serde(default)]
        epoch: Option<String>,
        #[serde(default)]
        ack: Option<u64>,
    },
    Ack {
        seq: u64,
    },
    Subscribe {
        session_id: String,
        /// Also send the chat view (`chat_snapshot`, then `chat_append` and
        /// `chat_update`). Daemons before M4 ignore it.
        #[serde(default, skip_serializing_if = "is_false")]
        chat: bool,
    },
    Unsubscribe {
        session_id: String,
    },
    Input {
        session_id: String,
        input: Input,
    },
    /// Forget this phone on the Mac (the phone's "Forget").
    Unpair,
}

/// Daemon to phone control messages. Session events and screens are sent as
/// the [`LocalMsg`] shapes, with `seq` added to events.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ServerMsg {
    Paired {
        device_id: String,
        device_secret: String,
        mac_id: String,
        mac_name: String,
    },
    Welcome {
        v: u32,
        mac_id: String,
        mac_name: String,
        /// The Mac's current addresses (`ip:port`), in the pairing link's
        /// order. Phones merge them into what they stored at pairing.
        #[serde(default)]
        addrs: Vec<String>,
        epoch: String,
        last_seq: u64,
        sessions: Vec<SessionInfo>,
        /// Optional parts of the protocol this daemon speaks (`chat`,
        /// `panel`, `commands`). Daemons before M4 leave it out.
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        features: Vec<String>,
        /// agy's built-in slash commands, for the phone's `/` list. Daemons
        /// without the `commands` feature leave it out.
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        commands: Vec<SlashCommand>,
    },
    /// Reply to `unpair`; the daemon closes the connection after it.
    Unpaired,
    Error {
        code: String,
        message: String,
        /// For `card_stale`: the session and the card the input named.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        session_id: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        card_id: Option<String>,
    },
}

impl ServerMsg {
    /// An `error` without session or card.
    pub fn error(code: &str, message: &str) -> ServerMsg {
        ServerMsg::Error {
            code: code.into(),
            message: message.into(),
            session_id: None,
            card_id: None,
        }
    }
}

/// Serialise a session event for the phone link, adding `seq`.
pub fn event_with_seq(msg: &LocalMsg, seq: u64) -> serde_json::Value {
    let mut v = serde_json::to_value(msg).expect("LocalMsg serialises");
    if let Some(o) = v.as_object_mut() {
        o.insert("seq".into(), serde_json::Value::from(seq));
    }
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn input_round_trips() {
        for (json, want) in [
            (r#"{"kind":"option","index":4}"#, Input::option(4)),
            (
                r#"{"kind":"option","index":4,"card_id":"c3"}"#,
                Input::Option {
                    index: 4,
                    card_id: Some("c3".into()),
                },
            ),
            (
                r#"{"kind":"text","text":"Teal","submit":true}"#,
                Input::Text {
                    text: "Teal".into(),
                    submit: true,
                    card_id: None,
                },
            ),
            (
                r#"{"kind":"text","text":"Teal","submit":true,"card_id":"c4"}"#,
                Input::Text {
                    text: "Teal".into(),
                    submit: true,
                    card_id: Some("c4".into()),
                },
            ),
            (
                r#"{"kind":"key","key":"shift-tab"}"#,
                Input::Key { key: Key::ShiftTab },
            ),
            (
                r#"{"kind":"key","key":"ctrl-c"}"#,
                Input::Key { key: Key::CtrlC },
            ),
            (
                r#"{"kind":"panel_action","action":"shift+a","panel_id":"p2"}"#,
                Input::PanelAction {
                    action: "shift+a".into(),
                    panel_id: "p2".into(),
                },
            ),
        ] {
            let got: Input = serde_json::from_str(json).unwrap();
            assert_eq!(got, want);
            assert_eq!(serde_json::to_string(&got).unwrap(), json);
        }
    }

    #[test]
    fn phone_messages_parse() {
        let m: PhoneMsg = serde_json::from_str(
            r#"{"type":"hello","v":1,"device_id":"d_1","secret":"s","epoch":"e_1","ack":41}"#,
        )
        .unwrap();
        assert_eq!(
            m,
            PhoneMsg::Hello {
                v: 1,
                device_id: "d_1".into(),
                secret: "s".into(),
                epoch: Some("e_1".into()),
                ack: Some(41)
            }
        );
        let m: PhoneMsg =
            serde_json::from_str(r#"{"type":"hello","v":1,"device_id":"d","secret":"s"}"#).unwrap();
        assert!(matches!(m, PhoneMsg::Hello { ack: None, .. }));
        let m: PhoneMsg = serde_json::from_str(
            r#"{"type":"input","session_id":"x","input":{"kind":"option","index":2},"extra":1}"#,
        )
        .unwrap();
        assert_eq!(
            m,
            PhoneMsg::Input {
                session_id: "x".into(),
                input: Input::option(2)
            }
        );
        let m: PhoneMsg = serde_json::from_str(r#"{"type":"unpair"}"#).unwrap();
        assert_eq!(m, PhoneMsg::Unpair);
        assert_eq!(Input::option(2).card_id(), None);
        assert_eq!(
            Input::Option {
                index: 2,
                card_id: Some("c1".into())
            }
            .card_id(),
            Some("c1")
        );
    }

    #[test]
    fn events_get_seq_and_snake_case() {
        let e = LocalMsg::State {
            session_id: "s".into(),
            state: SessionState::ExitPending,
        };
        let v = event_with_seq(&e, 7);
        assert_eq!(v["type"], "state");
        assert_eq!(v["state"], "exit_pending");
        assert_eq!(v["seq"], 7);
        assert!(e.is_queued_event());
        let s = LocalMsg::Screen {
            session_id: "s".into(),
            cols: 2,
            rows: 1,
            cursor: Cursor {
                row: 0,
                col: 0,
                visible: true,
            },
            alt_screen: true,
            lines: vec![vec![Run {
                t: "hi".into(),
                b: true,
                ..Default::default()
            }]],
        };
        assert!(!s.is_queued_event());
        assert_eq!(
            serde_json::to_string(&s).unwrap(),
            r#"{"type":"screen","session_id":"s","cols":2,"rows":1,"cursor":{"row":0,"col":0,"visible":true},"alt_screen":true,"lines":[[{"t":"hi","b":true}]]}"#
        );
    }

    #[test]
    fn chat_messages_serialise_flat() {
        let m = ChatMessage {
            id: 3,
            body: ChatBody::Tool {
                name: "Bash".into(),
                args: "ls -la".into(),
                status: ToolStatus::Done,
                output: vec![],
            },
            trimmed: false,
        };
        assert_eq!(
            serde_json::to_string(&m).unwrap(),
            r#"{"id":3,"kind":"tool","name":"Bash","args":"ls -la","status":"done","output":[]}"#
        );
        let gap: ChatMessage = serde_json::from_str(r#"{"id":4,"kind":"gap","extra":1}"#).unwrap();
        assert_eq!(gap.body, ChatBody::Gap);
        let agent: ChatMessage =
            serde_json::from_str(r#"{"id":5,"kind":"agent","text":"x","trimmed":true}"#).unwrap();
        assert!(agent.trimmed);
        assert_eq!(agent.text_len(), 1);
        let upd = LocalMsg::ChatUpdate {
            session_id: "s".into(),
            message: agent,
        };
        assert_eq!(upd.chat_session(), Some("s"));
        assert!(!upd.is_queued_event(), "chat is not queued or replayed");
        // The opt-in, and a subscribe from before it.
        let sub: PhoneMsg =
            serde_json::from_str(r#"{"type":"subscribe","session_id":"s","chat":true}"#).unwrap();
        assert_eq!(
            sub,
            PhoneMsg::Subscribe {
                session_id: "s".into(),
                chat: true
            }
        );
        assert_eq!(
            serde_json::to_string(&PhoneMsg::Subscribe {
                session_id: "s".into(),
                chat: false
            })
            .unwrap(),
            r#"{"type":"subscribe","session_id":"s"}"#
        );
    }

    #[test]
    fn server_messages_serialise() {
        let m = ServerMsg::error("token_used", "m");
        assert_eq!(
            serde_json::to_string(&m).unwrap(),
            r#"{"type":"error","code":"token_used","message":"m"}"#
        );
        let m = ServerMsg::Error {
            code: "card_stale".into(),
            message: "m".into(),
            session_id: Some("s".into()),
            card_id: Some("c1".into()),
        };
        assert_eq!(
            serde_json::to_string(&m).unwrap(),
            r#"{"type":"error","code":"card_stale","message":"m","session_id":"s","card_id":"c1"}"#
        );
        assert_eq!(
            serde_json::to_string(&ServerMsg::Unpaired).unwrap(),
            r#"{"type":"unpaired"}"#
        );
        // A welcome from an M1 daemon has no addrs.
        let w: ServerMsg = serde_json::from_str(
            r#"{"type":"welcome","v":1,"mac_id":"m","mac_name":"n","epoch":"e","last_seq":0,"sessions":[]}"#,
        )
        .unwrap();
        assert!(matches!(w, ServerMsg::Welcome { addrs, .. } if addrs.is_empty()));
    }
}
