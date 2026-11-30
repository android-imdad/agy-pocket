//! A command-line stand-in for the phone, for live runs against a real daemon.
//!
//! ```sh
//! cargo run --example phone_sim -- pair 'agypocket://pair?...' creds.json
//! cargo run --example phone_sim -- listen creds.json commands.fifo > events.jsonl
//! cargo run --example phone_sim -- listen creds.json commands.fifo --chat > events.jsonl
//! ```
//!
//! `listen` prints every message as one JSON line (screens are shortened to
//! their text), and reads commands from the FIFO, one per line:
//!
//! - `option N`: answer option N of the latest card, with its `card_id`.
//! - `answer WORDS...`: answer the latest card's write-in box, with its
//!   `card_id`.
//! - `text WORDS...`: free text for agy's input box, without a card id.
//! - `key NAME`, `subscribe`, `ack`.
//! - `chat`: subscribe with the chat view (`"chat": true`).
//! - `transcript`: print the chat of the session as the sim has rebuilt it
//!   from `chat_snapshot`, `chat_append` and `chat_update`: readable on
//!   stderr, and as `{"transcript": ...}` on stdout.
//!
//! With `--chat`, the sim subscribes with the chat view to each session it
//! acts on as soon as it learns of it, and prints the transcript when the
//! session ends.
//!
//! Commands act on the most recently started session: the newest one in the
//! `welcome`, or the last `session_started`. The sim remembers the id of the
//! latest `card` of that session and keeps it after `card_resolved`, so an
//! `option` sent after someone else answered carries the stale id, the way
//! a laggy phone's would, and gets `card_stale`. Before any card was seen,
//! `option` goes without a card id and gets `card_required`.

#[path = "../tests/common/mod.rs"]
mod common;

use std::time::Duration;

use agy_pocket_core::chat::transcript;
use agy_pocket_core::protocol::ChatMessage;
use agy_pocket_core::uri::PairUri;
use common::Phone;
use serde_json::{json, Value};
use tokio::io::AsyncBufReadExt;

fn short(v: &Value) -> Value {
    if v["type"] != "screen" {
        return v.clone();
    }
    let rows: Vec<String> = v["lines"]
        .as_array()
        .map(|ls| {
            ls.iter()
                .map(|l| {
                    l.as_array()
                        .map(|runs| {
                            runs.iter()
                                .filter_map(|r| r["t"].as_str())
                                .collect::<String>()
                        })
                        .unwrap_or_default()
                })
                .collect()
        })
        .unwrap_or_default();
    json!({"type": "screen", "session_id": v["session_id"], "rows": rows})
}

/// Apply a `chat_*` message to the sim's copy of that session's chat.
fn apply_chat(chats: &mut std::collections::HashMap<String, Vec<Value>>, v: &Value) {
    let Some(sid) = v["session_id"].as_str() else {
        return;
    };
    let chat = chats.entry(sid.to_string()).or_default();
    match v["type"].as_str() {
        Some("chat_snapshot") => {
            if v["part"] == 0 {
                chat.clear();
            }
            chat.extend(v["messages"].as_array().into_iter().flatten().cloned());
        }
        Some("chat_append") => chat.extend(v["messages"].as_array().into_iter().flatten().cloned()),
        Some("chat_update") => {
            if let Some(m) = chat.iter_mut().find(|m| m["id"] == v["message"]["id"]) {
                *m = v["message"].clone();
            }
        }
        _ => {}
    }
}

/// The readable transcript of a chat.
fn readable(chat: &[Value]) -> String {
    let msgs: Vec<ChatMessage> = chat
        .iter()
        .filter_map(|m| serde_json::from_value(m.clone()).ok())
        .collect();
    transcript(&msgs)
}

fn print_transcript(sid: &str, chat: &[Value]) {
    let text = readable(chat);
    eprintln!("--- chat of {sid}\n{text}---");
    println!(
        "{}",
        json!({"t": agy_pocket::daemon::now_ms(), "session_id": sid, "transcript": text})
    );
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.first().map(String::as_str) {
        Some("pair") => {
            let p = PairUri::parse(&args[1]).expect("pairing URI");
            let mut phone = None;
            for addr in &p.addrs {
                if let Ok(ph) = Phone::connect(addr, &p.fp).await {
                    phone = Some((ph, addr.clone()));
                    break;
                }
            }
            let (mut phone, addr) = phone.expect("no address connected with the pin");
            phone
                .send(json!({"type":"pair","v":1,"token":p.token,"device_name":"phone_sim"}))
                .await;
            let paired = phone.recv_type("paired").await;
            let creds = json!({"addr": addr, "fp": p.fp, "device_id": paired["device_id"], "secret": paired["device_secret"]});
            std::fs::write(&args[2], creds.to_string()).expect("write creds");
            println!(
                "{}",
                json!({"paired": paired["device_id"], "mac": paired["mac_name"], "addr": addr})
            );
        }
        Some("listen") => {
            let creds: Value =
                serde_json::from_str(&std::fs::read_to_string(&args[1]).expect("creds"))
                    .expect("json");
            let mut phone = Phone::connect(
                creds["addr"].as_str().unwrap(),
                creds["fp"].as_str().unwrap(),
            )
            .await
            .expect("connect");
            phone.send(json!({"type":"hello","v":1,"device_id":creds["device_id"],"secret":creds["secret"]})).await;
            let want_chat = args.iter().skip(3).any(|a| a == "--chat");
            let mut chats: std::collections::HashMap<String, Vec<Value>> = Default::default();
            let fifo = args[2].clone();
            let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<String>();
            tokio::spawn(async move {
                loop {
                    let Ok(f) = tokio::fs::OpenOptions::new().read(true).open(&fifo).await else {
                        return;
                    };
                    let mut lines = tokio::io::BufReader::new(f).lines();
                    while let Ok(Some(l)) = lines.next_line().await {
                        let _ = tx.send(l);
                    }
                }
            });
            let mut session: Option<String> = None;
            // The latest card of `session`; kept after card_resolved on purpose.
            let mut card: Option<String> = None;
            let mut last_seq = 0u64;
            loop {
                tokio::select! {
                    m = phone.recv(Duration::from_secs(3600)) => {
                        let Some(v) = m else {
                            println!("{}", json!({"closed": true}));
                            // The FIFO reader may be parked in a blocking open().
                            std::process::exit(0);
                        };
                        let id = |v: &Value| v.as_str().map(String::from);
                        let before = session.clone();
                        match v["type"].as_str() {
                            Some("welcome") => {
                                let newest = v["sessions"]
                                    .as_array()
                                    .and_then(|all| all.iter().max_by_key(|s| s["started_at"].as_u64()));
                                if let Some(s) = newest {
                                    session = id(&s["id"]);
                                    card = id(&s["card"]["id"]);
                                }
                            }
                            Some("session_started") => {
                                session = id(&v["session"]["id"]);
                                card = id(&v["session"]["card"]["id"]);
                            }
                            Some("card") if v["session_id"].as_str() == session.as_deref() => {
                                card = id(&v["card"]["id"]);
                            }
                            Some("session_ended") if want_chat => {
                                if let Some(sid) = v["session_id"].as_str() {
                                    print_transcript(sid, chats.get(sid).map(Vec::as_slice).unwrap_or(&[]));
                                }
                            }
                            _ => {}
                        }
                        apply_chat(&mut chats, &v);
                        if want_chat && session != before && v["type"] != "session_ended" {
                            if let Some(sid) = &session {
                                phone.send(json!({"type":"subscribe","session_id":sid,"chat":true})).await;
                            }
                        }
                        if let Some(s) = v["seq"].as_u64() {
                            last_seq = s;
                        }
                        println!("{}", json!({"t": agy_pocket::daemon::now_ms(), "msg": short(&v)}));
                    }
                    Some(cmd) = rx.recv() => {
                        let Some(sid) = session.clone() else { continue };
                        let (verb, rest) = cmd.split_once(' ').unwrap_or((cmd.as_str(), ""));
                        let with_card = |mut input: Value| {
                            if let Some(c) = &card {
                                input["card_id"] = json!(c);
                            }
                            json!({"type":"input","session_id":sid,"input":input})
                        };
                        let msg = match verb {
                            "option" => with_card(json!({"kind":"option","index":rest.trim().parse::<u32>().unwrap_or(0)})),
                            "answer" => with_card(json!({"kind":"text","text":rest,"submit":true})),
                            "text" => json!({"type":"input","session_id":sid,"input":{"kind":"text","text":rest,"submit":true}}),
                            "key" => json!({"type":"input","session_id":sid,"input":{"kind":"key","key":rest.trim()}}),
                            "subscribe" => json!({"type":"subscribe","session_id":sid}),
                            "chat" => json!({"type":"subscribe","session_id":sid,"chat":true}),
                            "ack" => json!({"type":"ack","seq":last_seq}),
                            "transcript" => {
                                print_transcript(&sid, chats.get(&sid).map(Vec::as_slice).unwrap_or(&[]));
                                continue;
                            }
                            _ => continue,
                        };
                        println!("{}", json!({"t": agy_pocket::daemon::now_ms(), "sent": msg}));
                        phone.send(msg).await;
                    }
                }
            }
        }
        _ => eprintln!("usage: phone_sim pair URI CREDS | listen CREDS FIFO [--chat]"),
    }
}
