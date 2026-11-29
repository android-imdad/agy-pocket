//! Wire types for protocol v1 (see `protocol/PROTOCOL.md`).

use serde::{Deserialize, Serialize};

pub const PROTOCOL_VERSION: u32 = 1;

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
            Input::Key { .. } => None,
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
