//! The daemon: a Unix socket for wrappers and the CLI, and a TLS 1.3
//! WebSocket server for paired phones. It makes no outbound connections.

use std::collections::{BTreeMap, HashMap, VecDeque};
use std::fs;
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use agy_pocket_core::addrs::{self, IfaceAddr};
use agy_pocket_core::chat::ChatMirror;
use agy_pocket_core::commands;
use agy_pocket_core::ids;
use agy_pocket_core::pairing::{Device, DeviceStore, PairingTokens, TOKEN_TTL_MS};
use agy_pocket_core::protocol::{
    event_with_seq, Input, LocalMsg, PhoneMsg, ServerMsg, SessionInfo, SessionState, FEATURES,
    PROTOCOL_VERSION,
};
use agy_pocket_core::ratelimit::RateLimiter;
use agy_pocket_core::uri::PairUri;
use futures_util::{SinkExt, StreamExt};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream, UnixListener, UnixStream};
use tokio::sync::mpsc;
use tokio_rustls::TlsAcceptor;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tokio_tungstenite::tungstenite::protocol::WebSocketConfig;
use tokio_tungstenite::tungstenite::{http, Message};

use crate::state::{self, Config};
use crate::tls::Identity;

pub const QUEUE_LIMIT: usize = 1000;
pub const PING_INTERVAL: Duration = Duration::from_secs(20);
pub const AUTH_TIMEOUT: Duration = Duration::from_secs(10);
pub const MAX_MESSAGE: usize = 1 << 20;
/// Inputs waiting for the wrapper's `input_result`; older ones are dropped.
pub const PENDING_INPUT_LIMIT: usize = 256;

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub struct Options {
    pub dir: PathBuf,
    pub port: Option<u16>,
    pub bind: Option<String>,
    pub pair_ttl_ms: u64,
    pub mac_name: Option<String>,
    /// Testing only: advertise these `ip:port` addresses instead of the
    /// interfaces' (`agy-pocket daemon --advertise`).
    pub advertise: Option<Vec<String>>,
}

impl Options {
    pub fn new(dir: PathBuf) -> Self {
        Options {
            dir,
            port: None,
            bind: None,
            pair_ttl_ms: TOKEN_TTL_MS,
            mac_name: None,
            advertise: None,
        }
    }
}

enum WsOut {
    Text(String),
    Close,
}

struct Conn {
    device_id: String,
    tx: mpsc::UnboundedSender<WsOut>,
    /// Subscribed sessions, and whether the subscription wants the chat.
    subs: HashMap<String, bool>,
}

struct Session {
    info: SessionInfo,
    screen: Option<String>,
    /// The chat as the wrapper last sent it, in memory only, for the
    /// snapshot a phone gets when it subscribes. Gone with the session.
    chat: ChatMirror,
    /// The last `panel` message (open or closed), for subscribers.
    panel: Option<String>,
    /// The id of the open panel, for `panel_action`.
    panel_id: Option<String>,
    input: mpsc::UnboundedSender<String>,
    /// The wrapper connection that registered it. A wrapper that reconnects
    /// registers the same id again from a new connection.
    local: u64,
}

/// Phone input sent to a wrapper, until its `input_result` comes back.
struct PendingInput {
    conn_id: u64,
    session_id: String,
    card_id: Option<String>,
}

/// Why the daemon refused phone input.
#[derive(Debug, PartialEq, Eq)]
enum InputError {
    UnknownSession,
    CardStale,
    CardRequired,
    PanelStale,
}

type ChangeFn = Arc<dyn Fn() + Send + Sync>;

struct Hub {
    mac_id: String,
    mac_name: String,
    epoch: String,
    seq: u64,
    devices: DeviceStore,
    queues: HashMap<String, VecDeque<(u64, String)>>,
    conns: HashMap<u64, Conn>,
    next_conn: u64,
    sessions: BTreeMap<String, Session>,
    tokens: PairingTokens,
    limiter: RateLimiter,
    on_change: Option<ChangeFn>,
    next_local: u64,
    next_req: u64,
    pending: BTreeMap<u64, PendingInput>,
}

fn error_json(code: &str, message: &str) -> String {
    serde_json::to_string(&ServerMsg::error(code, message)).expect("serialises")
}

/// The `panel` message for a session without an open panel.
fn closed_panel_json(sid: &str) -> String {
    serde_json::to_string(&LocalMsg::Panel {
        session_id: sid.to_string(),
        panel: None,
    })
    .expect("serialises")
}

/// The `error` for refused input (`card_stale`, `card_required`, or a code
/// from the wrapper), naming the session and the card the input named.
fn input_error_json(code: &str, session_id: &str, card_id: Option<String>) -> String {
    let message = match code {
        "card_stale" => "this card was already answered",
        "card_required" => "an answer must name its card (card_id)",
        "panel_open" => "an agy panel stayed open, so nothing was typed",
        "panel_stale" => "this panel is no longer open on the Mac",
        _ => "the Mac refused this input",
    };
    serde_json::to_string(&ServerMsg::Error {
        code: code.into(),
        message: message.into(),
        session_id: Some(session_id.to_string()),
        card_id,
    })
    .expect("serialises")
}

impl Hub {
    fn changed(&self) {
        if let Some(f) = &self.on_change {
            f();
        }
    }

    /// Assign a seq, queue for every device, send to every connection.
    fn broadcast(&mut self, msg: &LocalMsg) {
        self.seq += 1;
        let json = event_with_seq(msg, self.seq).to_string();
        for d in self.devices.devices() {
            let q = self.queues.entry(d.device_id.clone()).or_default();
            q.push_back((self.seq, json.clone()));
            while q.len() > QUEUE_LIMIT {
                q.pop_front();
            }
        }
        for c in self.conns.values() {
            let _ = c.tx.send(WsOut::Text(json.clone()));
        }
    }

    fn welcome(&self, addrs: Vec<String>) -> String {
        serde_json::to_string(&ServerMsg::Welcome {
            v: PROTOCOL_VERSION,
            mac_id: self.mac_id.clone(),
            mac_name: self.mac_name.clone(),
            addrs,
            epoch: self.epoch.clone(),
            last_seq: self.seq,
            sessions: self.sessions.values().map(|s| s.info.clone()).collect(),
            features: FEATURES.iter().map(|f| f.to_string()).collect(),
            commands: commands::builtin(),
        })
        .expect("serialises")
    }

    /// Register an authenticated connection: welcome, then the replay, in
    /// order, before any live event can reach the channel.
    fn register(
        &mut self,
        device_id: &str,
        tx: mpsc::UnboundedSender<WsOut>,
        ack: Option<u64>,
        addrs: Vec<String>,
    ) -> u64 {
        if let Some(ack) = ack {
            self.ack(device_id, ack);
        }
        let _ = tx.send(WsOut::Text(self.welcome(addrs)));
        if let Some(q) = self.queues.get(device_id) {
            for (_, json) in q {
                let _ = tx.send(WsOut::Text(json.clone()));
            }
        }
        self.next_conn += 1;
        let id = self.next_conn;
        self.conns.insert(
            id,
            Conn {
                device_id: device_id.to_string(),
                tx,
                subs: HashMap::new(),
            },
        );
        self.changed();
        id
    }

    fn unregister(&mut self, conn_id: u64) {
        if self.conns.remove(&conn_id).is_some() {
            self.changed();
        }
    }

    fn ack(&mut self, device_id: &str, seq: u64) {
        if let Some(q) = self.queues.get_mut(device_id) {
            while q.front().is_some_and(|(s, _)| *s <= seq) {
                q.pop_front();
            }
        }
    }

    /// A wrapper registered a session. `resumed`: it ran before, under a
    /// daemon that went away (or on a wrapper connection that broke), and
    /// `info` holds its current state and card.
    fn add_session(
        &mut self,
        info: SessionInfo,
        input: mpsc::UnboundedSender<String>,
        local: u64,
        resumed: bool,
    ) {
        let id = info.id.clone();
        self.sessions.insert(
            id,
            Session {
                info: info.clone(),
                screen: None,
                chat: ChatMirror::default(),
                panel: None,
                panel_id: None,
                input,
                local,
            },
        );
        self.broadcast(&LocalMsg::SessionStarted {
            session: info,
            resumed,
        });
        self.changed();
    }

    /// A session event from its wrapper.
    fn apply(&mut self, sid: &str, msg: LocalMsg) {
        let Some(s) = self.sessions.get_mut(sid) else {
            return;
        };
        match &msg {
            LocalMsg::State { session_id, state } if session_id == sid => s.info.state = *state,
            LocalMsg::Card { session_id, card } if session_id == sid => {
                s.info.card = Some(card.clone())
            }
            LocalMsg::CardResolved {
                session_id,
                card_id,
            } if session_id == sid => {
                if s.info.card.as_ref().is_some_and(|c| &c.id == card_id) {
                    s.info.card = None;
                }
            }
            LocalMsg::Finished { session_id } if session_id == sid => {}
            LocalMsg::SessionEnded { session_id, .. } if session_id == sid => {
                self.sessions.remove(sid);
                self.pending.retain(|_, p| p.session_id != sid);
            }
            _ => return,
        }
        self.broadcast(&msg);
        self.changed();
    }

    /// The wrapper connection `local` closed without `session_ended`. A
    /// session that a newer connection registered again is left alone.
    fn end_session(&mut self, sid: &str, local: u64) {
        if self.sessions.get(sid).is_some_and(|s| s.local == local) {
            self.apply(
                sid,
                LocalMsg::SessionEnded {
                    session_id: sid.to_string(),
                    exit_code: None,
                },
            );
        }
    }

    fn screen(&mut self, sid: &str, json: String) {
        let Some(s) = self.sessions.get_mut(sid) else {
            return;
        };
        for c in self.conns.values().filter(|c| c.subs.contains_key(sid)) {
            let _ = c.tx.send(WsOut::Text(json.clone()));
        }
        s.screen = Some(json);
    }

    /// A `panel` message from the wrapper: keep it, and pass it on to every
    /// phone subscribed to the session (with or without the chat).
    fn panel(&mut self, sid: &str, json: String, panel_id: Option<String>) {
        let Some(s) = self.sessions.get_mut(sid) else {
            return;
        };
        for c in self.conns.values().filter(|c| c.subs.contains_key(sid)) {
            let _ = c.tx.send(WsOut::Text(json.clone()));
        }
        s.panel = Some(json);
        s.panel_id = panel_id;
    }

    /// A chat message from the wrapper (`chat_snapshot`, `chat_append`,
    /// `chat_update`): keep it, and pass it on to the phones that asked for
    /// this session's chat.
    fn chat(&mut self, sid: &str, msg: &LocalMsg) {
        let Some(s) = self.sessions.get_mut(sid) else {
            return;
        };
        let Some(changed) = s.chat.apply(msg) else {
            return;
        };
        let json = serde_json::to_string(&changed).expect("serialises");
        for c in self
            .conns
            .values()
            .filter(|c| c.subs.get(sid) == Some(&true))
        {
            let _ = c.tx.send(WsOut::Text(json.clone()));
        }
    }

    /// Subscribe a connection to a session's screen, and with `chat` to its
    /// chat: the latest screen, the panel (null when none is open) and the
    /// whole chat go out at once.
    fn subscribe(&mut self, conn_id: u64, sid: &str, chat: bool) -> bool {
        let Some(s) = self.sessions.get(sid) else {
            return false;
        };
        let screen = s.screen.clone();
        let panel = s.panel.clone().unwrap_or_else(|| closed_panel_json(sid));
        let snapshot = chat.then(|| s.chat.snapshot(sid));
        if let Some(c) = self.conns.get_mut(&conn_id) {
            c.subs.insert(sid.to_string(), chat);
            if let Some(json) = screen {
                let _ = c.tx.send(WsOut::Text(json));
            }
            let _ = c.tx.send(WsOut::Text(panel));
            for part in snapshot.into_iter().flatten() {
                let json = serde_json::to_string(&part).expect("serialises");
                let _ = c.tx.send(WsOut::Text(json));
            }
        }
        true
    }

    /// Forward phone input to the session's wrapper. Refused here: a card
    /// answer without `card_id` (an option, or text while a write-in card is
    /// open), and one naming a card that is not the session's open card. The
    /// wrapper, which knows whether the card was already answered, checks
    /// again.
    fn input(&mut self, conn_id: u64, sid: &str, input: Input) -> Result<(), InputError> {
        let Some(s) = self.sessions.get(sid) else {
            return Err(InputError::UnknownSession);
        };
        let write_in_open = s
            .info
            .card
            .as_ref()
            .is_some_and(|c| c.write_in || c.answer_open);
        match &input {
            Input::Option { card_id: None, .. } => return Err(InputError::CardRequired),
            Input::Text { card_id: None, .. } if write_in_open => {
                return Err(InputError::CardRequired)
            }
            _ => {}
        }
        let card_id = input.card_id().map(str::to_string);
        if let Some(id) = &card_id {
            if s.info.card.as_ref().map(|c| &c.id) != Some(id) {
                return Err(InputError::CardStale);
            }
        }
        // A panel action for a panel that is no longer open. The wrapper
        // checks again against the screen.
        if let Input::PanelAction { panel_id, .. } = &input {
            if s.panel_id.as_ref() != Some(panel_id) {
                return Err(InputError::PanelStale);
            }
        }
        self.next_req += 1;
        let req = self.next_req;
        let line = serde_json::to_string(&LocalMsg::Input {
            input,
            req: Some(req),
        })
        .expect("serialises");
        if s.input.send(line).is_err() {
            return Err(InputError::UnknownSession);
        }
        self.pending.insert(
            req,
            PendingInput {
                conn_id,
                session_id: sid.to_string(),
                card_id,
            },
        );
        while self.pending.len() > PENDING_INPUT_LIMIT {
            self.pending.pop_first();
        }
        Ok(())
    }

    /// The wrapper's verdict on input `req`: a refusal goes back to the
    /// phone connection that sent it.
    fn input_result(&mut self, sid: &str, req: u64, error: Option<String>) {
        let Some(p) = self.pending.remove(&req) else {
            return;
        };
        if p.session_id != sid {
            return;
        }
        if let (Some(code), Some(c)) = (error, self.conns.get(&p.conn_id)) {
            let _ =
                c.tx.send(WsOut::Text(input_error_json(&code, sid, p.card_id)));
        }
    }

    /// The phone asked to be forgotten: revoke it, acknowledge on this
    /// connection, and close every connection of the device.
    fn unpair(&mut self, conn_id: u64, device_id: &str) -> io::Result<()> {
        self.devices.remove(device_id)?;
        self.queues.remove(device_id);
        let doomed: Vec<u64> = self
            .conns
            .iter()
            .filter(|(_, c)| c.device_id == device_id)
            .map(|(id, _)| *id)
            .collect();
        for id in doomed {
            if let Some(c) = self.conns.remove(&id) {
                let json = if id == conn_id {
                    serde_json::to_string(&ServerMsg::Unpaired).expect("serialises")
                } else {
                    error_json("revoked", "this phone was removed on the Mac")
                };
                let _ = c.tx.send(WsOut::Text(json));
                let _ = c.tx.send(WsOut::Close);
            }
        }
        self.changed();
        Ok(())
    }

    fn revoke(&mut self, device_id: &str) -> io::Result<bool> {
        let removed = self.devices.remove(device_id)?;
        self.queues.remove(device_id);
        let doomed: Vec<u64> = self
            .conns
            .iter()
            .filter(|(_, c)| c.device_id == device_id)
            .map(|(id, _)| *id)
            .collect();
        for id in doomed {
            if let Some(c) = self.conns.remove(&id) {
                let _ = c.tx.send(WsOut::Text(error_json(
                    "revoked",
                    "this phone was removed on the Mac",
                )));
                let _ = c.tx.send(WsOut::Close);
            }
        }
        if removed {
            self.changed();
        }
        Ok(removed)
    }
}

/// A summary for the menu and `agy-pocket status`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SessionSummary {
    pub id: String,
    pub project: String,
    pub state: SessionState,
    pub started_at: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DeviceSummary {
    pub device_id: String,
    pub name: String,
    pub paired_at: u64,
    pub connected: bool,
}

struct Shared {
    hub: Mutex<Hub>,
    port: u16,
    bind: IpAddr,
    socket: PathBuf,
    pin: String,
    advertise: Option<Vec<String>>,
}

/// A running daemon. Cloning shares it.
#[derive(Clone)]
pub struct Handle {
    shared: Arc<Shared>,
}

impl Handle {
    fn hub(&self) -> MutexGuard<'_, Hub> {
        self.shared.hub.lock().expect("hub lock")
    }

    pub fn port(&self) -> u16 {
        self.shared.port
    }

    pub fn socket_path(&self) -> &Path {
        &self.shared.socket
    }

    pub fn pin(&self) -> &str {
        &self.shared.pin
    }

    pub fn mac_name(&self) -> String {
        self.hub().mac_name.clone()
    }

    /// The addresses phones are told to try, now: the `--advertise` list
    /// if one was given, else the bind address, else the interfaces'.
    pub fn advertised_addrs(&self) -> Vec<String> {
        match &self.shared.advertise {
            Some(list) => list.clone(),
            None => interface_addrs(self.shared.bind, self.shared.port),
        }
    }

    /// Called (with the daemon's lock held) whenever sessions or devices
    /// change. It must not call back into the handle.
    pub fn set_on_change(&self, f: impl Fn() + Send + Sync + 'static) {
        self.hub().on_change = Some(Arc::new(f));
    }

    /// A fresh pairing URI and its expiry time.
    pub fn pair_payload(&self) -> (String, u64) {
        let addrs = self.advertised_addrs();
        let mut hub = self.hub();
        let (token, expires_at) = hub.tokens.issue(now_ms());
        let uri = PairUri {
            name: hub.mac_name.clone(),
            addrs,
            fp: self.shared.pin.clone(),
            token,
        };
        (uri.to_uri(), expires_at)
    }

    pub fn sessions(&self) -> Vec<SessionSummary> {
        self.hub()
            .sessions
            .values()
            .map(|s| SessionSummary {
                id: s.info.id.clone(),
                project: s.info.project.clone(),
                state: s.info.state,
                started_at: s.info.started_at,
            })
            .collect()
    }

    pub fn devices(&self) -> Vec<DeviceSummary> {
        let hub = self.hub();
        hub.devices
            .devices()
            .iter()
            .map(|d: &Device| DeviceSummary {
                device_id: d.device_id.clone(),
                name: d.name.clone(),
                paired_at: d.paired_at,
                connected: hub.conns.values().any(|c| c.device_id == d.device_id),
            })
            .collect()
    }

    pub fn revoke(&self, device_id: &str) -> io::Result<bool> {
        self.hub().revoke(device_id)
    }

    /// Remove the socket file (on quit), so wrappers fall back at once.
    pub fn shutdown(&self) {
        let _ = fs::remove_file(&self.shared.socket);
    }

    fn control(&self, cmd: &str, device_id: Option<String>) -> String {
        let reply = match cmd {
            "pair_token" => {
                let (uri, expires_at) = self.pair_payload();
                LocalMsg::PairPayload { uri, expires_at }
            }
            "status" => LocalMsg::Status {
                mac_name: self.mac_name(),
                port: self.port(),
                sessions: self
                    .sessions()
                    .into_iter()
                    .map(|s| serde_json::json!({"id": s.id, "project": s.project, "state": s.state, "started_at": s.started_at}))
                    .collect(),
                devices: self
                    .devices()
                    .into_iter()
                    .map(|d| serde_json::json!({"device_id": d.device_id, "name": d.name, "paired_at": d.paired_at, "connected": d.connected}))
                    .collect(),
            },
            "revoke" => match device_id.map(|d| self.revoke(&d)) {
                Some(Ok(true)) => LocalMsg::Ok,
                Some(Ok(false)) => LocalMsg::Error { code: "unknown_device".into(), message: "no such device".into() },
                Some(Err(e)) => LocalMsg::Error { code: "io".into(), message: e.to_string() },
                None => LocalMsg::Error { code: "bad_request".into(), message: "device_id missing".into() },
            },
            _ => LocalMsg::Error { code: "bad_request".into(), message: format!("unknown command {cmd}") },
        };
        serde_json::to_string(&reply).expect("serialises")
    }

    /// Authenticate the first message of a phone connection.
    fn authenticate(
        &self,
        ip: IpAddr,
        text: &str,
        tx: &mpsc::UnboundedSender<WsOut>,
    ) -> Result<(u64, String), String> {
        let now = now_ms();
        let addrs = self.advertised_addrs();
        let mut hub = self.hub();
        if hub.limiter.is_blocked(ip, now) {
            return Err(error_json(
                "rate_limited",
                "too many failed attempts; try again in 15 minutes",
            ));
        }
        let fail = |hub: &mut Hub, code: &str, message: &str| {
            hub.limiter.record_failure(ip, now);
            Err(error_json(code, message))
        };
        match serde_json::from_str::<PhoneMsg>(text) {
            Ok(PhoneMsg::Pair {
                v,
                token,
                device_name,
            }) => {
                if v != PROTOCOL_VERSION {
                    return Err(error_json("version", "unsupported protocol version"));
                }
                if let Err(e) = hub.tokens.consume(&token, now) {
                    return fail(&mut hub, e.code(), e.message());
                }
                let (device, secret) = match hub.devices.add(&device_name, now) {
                    Ok(x) => x,
                    Err(e) => return Err(error_json("io", &e.to_string())),
                };
                hub.limiter.record_success(ip);
                hub.queues.insert(device.device_id.clone(), VecDeque::new());
                let paired = ServerMsg::Paired {
                    device_id: device.device_id.clone(),
                    device_secret: secret,
                    mac_id: hub.mac_id.clone(),
                    mac_name: hub.mac_name.clone(),
                };
                let _ = tx.send(WsOut::Text(
                    serde_json::to_string(&paired).expect("serialises"),
                ));
                let id = hub.register(&device.device_id, tx.clone(), None, addrs);
                Ok((id, device.device_id))
            }
            Ok(PhoneMsg::Hello {
                v,
                device_id,
                secret,
                epoch,
                ack,
            }) => {
                if v != PROTOCOL_VERSION {
                    return Err(error_json("version", "unsupported protocol version"));
                }
                if !hub.devices.verify(&device_id, &secret) {
                    return fail(&mut hub, "auth_failed", "unknown device or wrong secret");
                }
                hub.limiter.record_success(ip);
                hub.devices.touch(&device_id, now);
                let _ = hub.devices.save();
                let ack = if epoch.as_deref() == Some(hub.epoch.as_str()) {
                    ack
                } else {
                    None
                };
                let id = hub.register(&device_id, tx.clone(), ack, addrs);
                Ok((id, device_id))
            }
            Ok(_) => fail(&mut hub, "not_authenticated", "send pair or hello first"),
            Err(_) => fail(&mut hub, "bad_request", "malformed message"),
        }
    }

    fn handle_phone(
        &self,
        conn_id: u64,
        device_id: &str,
        text: &str,
        tx: &mpsc::UnboundedSender<WsOut>,
    ) {
        let mut hub = self.hub();
        match serde_json::from_str::<PhoneMsg>(text) {
            Ok(PhoneMsg::Ack { seq }) => hub.ack(device_id, seq),
            Ok(PhoneMsg::Subscribe { session_id, chat }) => {
                if !hub.subscribe(conn_id, &session_id, chat) {
                    let _ = tx.send(WsOut::Text(error_json(
                        "unknown_session",
                        "no such session",
                    )));
                }
            }
            Ok(PhoneMsg::Unsubscribe { session_id }) => {
                if let Some(c) = hub.conns.get_mut(&conn_id) {
                    c.subs.remove(&session_id);
                }
            }
            Ok(PhoneMsg::Input { session_id, input }) => {
                let card_id = input.card_id().map(str::to_string);
                match hub.input(conn_id, &session_id, input) {
                    Ok(()) => {}
                    Err(InputError::UnknownSession) => {
                        let _ = tx.send(WsOut::Text(error_json(
                            "unknown_session",
                            "no such session",
                        )));
                    }
                    Err(InputError::CardStale) => {
                        let json = input_error_json("card_stale", &session_id, card_id);
                        let _ = tx.send(WsOut::Text(json));
                    }
                    Err(InputError::CardRequired) => {
                        let json = input_error_json("card_required", &session_id, None);
                        let _ = tx.send(WsOut::Text(json));
                    }
                    Err(InputError::PanelStale) => {
                        let json = input_error_json("panel_stale", &session_id, None);
                        let _ = tx.send(WsOut::Text(json));
                    }
                }
            }
            Ok(PhoneMsg::Unpair) => {
                if let Err(e) = hub.unpair(conn_id, device_id) {
                    let _ = tx.send(WsOut::Text(error_json("io", &e.to_string())));
                }
            }
            Ok(PhoneMsg::Pair { .. } | PhoneMsg::Hello { .. }) => {
                let _ = tx.send(WsOut::Text(error_json(
                    "bad_request",
                    "already authenticated",
                )));
            }
            Err(_) => {
                let _ = tx.send(WsOut::Text(error_json("bad_request", "malformed message")));
            }
        }
    }
}

/// The Mac's addresses for phones, from its interfaces (see
/// [`addrs::advertised`]: up, non-loopback IPv4 without link-local; LAN,
/// then Tailscale, then the rest). A specific bind address is the only one.
pub fn interface_addrs(bind: IpAddr, port: u16) -> Vec<String> {
    if !bind.is_unspecified() {
        return vec![format!("{bind}:{port}")];
    }
    let ifaces: Vec<IfaceAddr> = if_addrs::get_if_addrs()
        .unwrap_or_default()
        .into_iter()
        .filter_map(|i| match i.ip() {
            IpAddr::V4(ip) => Some(IfaceAddr {
                up: i.is_oper_up(),
                loopback: i.is_loopback(),
                name: i.name,
                ip,
            }),
            IpAddr::V6(_) => None,
        })
        .collect();
    let found = addrs::advertised(&ifaces, port);
    if found.is_empty() {
        vec![format!("127.0.0.1:{port}")]
    } else {
        found
    }
}

/// Start the daemon's listeners on the current tokio runtime.
pub async fn start(opts: Options) -> io::Result<Handle> {
    state::ensure_dir(&opts.dir)?;
    let config = Config::load_or_create(&opts.dir)?;
    let port = opts.port.unwrap_or(config.port);
    let bind: IpAddr = opts.bind.unwrap_or(config.bind).parse().map_err(|e| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("bad bind address: {e}"),
        )
    })?;
    let identity = Identity::load_or_create(&opts.dir)?;
    let acceptor = TlsAcceptor::from(identity.server_config()?);
    let devices = DeviceStore::load(&opts.dir.join("devices.json"))?;
    let mac_id = state::mac_id(&opts.dir)?;

    let socket = state::socket_path(&opts.dir);
    if UnixStream::connect(&socket).await.is_ok() {
        return Err(io::Error::new(
            io::ErrorKind::AddrInUse,
            "another agy-pocket daemon is already running",
        ));
    }
    let _ = fs::remove_file(&socket);
    let unix = UnixListener::bind(&socket)?;
    fs::set_permissions(&socket, fs::Permissions::from_mode(0o600))?;
    let tcp = TcpListener::bind(SocketAddr::new(bind, port)).await?;
    let port = tcp.local_addr()?.port();

    let queues = devices
        .devices()
        .iter()
        .map(|d| (d.device_id.clone(), VecDeque::new()))
        .collect();
    let hub = Hub {
        mac_id,
        mac_name: opts.mac_name.unwrap_or_else(state::mac_name),
        epoch: ids::prefixed_id("e_"),
        seq: 0,
        devices,
        queues,
        conns: HashMap::new(),
        next_conn: 0,
        sessions: BTreeMap::new(),
        tokens: PairingTokens::new(opts.pair_ttl_ms),
        limiter: RateLimiter::default(),
        on_change: None,
        next_local: 0,
        next_req: 0,
        pending: BTreeMap::new(),
    };
    let handle = Handle {
        shared: Arc::new(Shared {
            hub: Mutex::new(hub),
            port,
            bind,
            socket,
            pin: identity.pin(),
            advertise: opts.advertise,
        }),
    };

    let h = handle.clone();
    tokio::spawn(async move {
        loop {
            match unix.accept().await {
                Ok((stream, _)) => {
                    let h = h.clone();
                    tokio::spawn(async move { serve_local(stream, h).await });
                }
                Err(_) => tokio::time::sleep(Duration::from_millis(100)).await,
            }
        }
    });
    let h = handle.clone();
    tokio::spawn(async move {
        loop {
            match tcp.accept().await {
                Ok((stream, peer)) => {
                    let (h, acceptor) = (h.clone(), acceptor.clone());
                    tokio::spawn(async move { serve_ws(stream, peer, acceptor, h).await });
                }
                Err(_) => tokio::time::sleep(Duration::from_millis(100)).await,
            }
        }
    });
    Ok(handle)
}

async fn serve_local(stream: UnixStream, h: Handle) {
    let (r, mut w) = stream.into_split();
    let mut lines = BufReader::new(r).lines();
    let Ok(Some(first)) = lines.next_line().await else {
        return;
    };
    match serde_json::from_str::<LocalMsg>(&first) {
        Ok(LocalMsg::WrapperHello {
            session, resumed, ..
        }) => {
            let sid = session.id.clone();
            let (tx, mut rx) = mpsc::unbounded_channel::<String>();
            let local = {
                let mut hub = h.hub();
                hub.next_local += 1;
                let local = hub.next_local;
                hub.add_session(session, tx, local, resumed);
                local
            };
            let writer = tokio::spawn(async move {
                while let Some(line) = rx.recv().await {
                    if w.write_all(format!("{line}\n").as_bytes()).await.is_err() {
                        break;
                    }
                }
            });
            let mut ended = false;
            while let Ok(Some(line)) = lines.next_line().await {
                match serde_json::from_str::<LocalMsg>(&line) {
                    Ok(LocalMsg::Screen { session_id, .. }) if session_id == sid => {
                        h.hub().screen(&sid, line)
                    }
                    Ok(LocalMsg::Panel { session_id, panel }) if session_id == sid => {
                        h.hub().panel(&sid, line, panel.map(|p| p.id))
                    }
                    Ok(m) if m.chat_session() == Some(sid.as_str()) => h.hub().chat(&sid, &m),
                    Ok(m @ LocalMsg::SessionEnded { .. }) => {
                        h.hub().apply(&sid, m);
                        ended = true;
                        break;
                    }
                    Ok(LocalMsg::InputResult { req, error }) => {
                        h.hub().input_result(&sid, req, error)
                    }
                    Ok(m) if m.is_queued_event() => h.hub().apply(&sid, m),
                    _ => {}
                }
            }
            if !ended {
                h.hub().end_session(&sid, local);
            }
            writer.abort();
        }
        Ok(LocalMsg::Control { cmd, device_id }) => {
            let reply = h.control(&cmd, device_id);
            let _ = w.write_all(format!("{reply}\n").as_bytes()).await;
        }
        _ => {}
    }
}

async fn serve_ws(tcp: TcpStream, peer: SocketAddr, acceptor: TlsAcceptor, h: Handle) {
    let _ = tcp.set_nodelay(true);
    let Ok(Ok(tls)) = tokio::time::timeout(AUTH_TIMEOUT, acceptor.accept(tcp)).await else {
        return;
    };
    // The callback signature is fixed by tungstenite.
    #[allow(clippy::result_large_err)]
    let check_path = |req: &Request, resp: Response| -> Result<Response, ErrorResponse> {
        if req.uri().path() == "/v1" {
            Ok(resp)
        } else {
            let mut e = ErrorResponse::new(Some("not found".into()));
            *e.status_mut() = http::StatusCode::NOT_FOUND;
            Err(e)
        }
    };
    let cfg = WebSocketConfig::default()
        .max_message_size(Some(MAX_MESSAGE))
        .max_frame_size(Some(MAX_MESSAGE));
    let Ok(Ok(ws)) = tokio::time::timeout(
        AUTH_TIMEOUT,
        tokio_tungstenite::accept_hdr_async_with_config(tls, check_path, Some(cfg)),
    )
    .await
    else {
        return;
    };
    let (mut sink, mut source) = ws.split();

    let first = tokio::time::timeout(AUTH_TIMEOUT, async {
        while let Some(Ok(m)) = source.next().await {
            match m {
                Message::Text(t) => return Some(t.as_str().to_string()),
                Message::Ping(_) | Message::Pong(_) => continue,
                _ => return None,
            }
        }
        None
    })
    .await;
    let Ok(Some(first)) = first else {
        let _ = sink.close().await;
        return;
    };
    let (tx, mut rx) = mpsc::unbounded_channel::<WsOut>();
    let (conn_id, device_id) = match h.authenticate(peer.ip(), &first, &tx) {
        Ok(x) => x,
        Err(err) => {
            let _ = sink.send(Message::text(err)).await;
            let _ = sink.close().await;
            return;
        }
    };

    let writer = tokio::spawn(async move {
        let mut ping = tokio::time::interval(PING_INTERVAL);
        ping.tick().await;
        loop {
            tokio::select! {
                m = rx.recv() => match m {
                    Some(WsOut::Text(t)) => {
                        if sink.send(Message::text(t)).await.is_err() {
                            break;
                        }
                    }
                    Some(WsOut::Close) | None => {
                        let _ = sink.close().await;
                        break;
                    }
                },
                _ = ping.tick() => {
                    if sink.send(Message::Ping(Vec::new().into())).await.is_err() {
                        break;
                    }
                }
            }
        }
    });
    while let Some(m) = source.next().await {
        match m {
            Ok(Message::Text(t)) => h.handle_phone(conn_id, &device_id, t.as_str(), &tx),
            Ok(Message::Close(_)) | Err(_) => break,
            Ok(_) => {}
        }
    }
    h.hub().unregister(conn_id);
    drop(tx);
    let _ = tokio::time::timeout(Duration::from_secs(2), writer).await;
}
