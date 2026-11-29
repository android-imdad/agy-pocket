//! A command-line stand-in for the phone, for live runs against a real daemon.
//!
//! ```sh
//! cargo run --example phone_sim -- pair 'agypocket://pair?...' creds.json
//! cargo run --example phone_sim -- listen creds.json commands.fifo > events.jsonl
//! ```
//!
//! `listen` prints every message as one JSON line (screens are shortened to
//! their text), and reads commands from the FIFO, one per line:
//! `option N`, `text WORDS...`, `key NAME`, `subscribe`, `ack`. Commands act on
//! the most recently started session.

#[path = "../tests/common/mod.rs"]
mod common;

use std::time::Duration;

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
            let mut last_seq = 0u64;
            loop {
                tokio::select! {
                    m = phone.recv(Duration::from_secs(3600)) => {
                        let Some(v) = m else {
                            println!("{}", json!({"closed": true}));
                            // The FIFO reader may be parked in a blocking open().
                            std::process::exit(0);
                        };
                        if v["type"] == "session_started" {
                            session = v["session"]["id"].as_str().map(String::from);
                        }
                        if let Some(s) = v["seq"].as_u64() {
                            last_seq = s;
                        }
                        println!("{}", json!({"t": agy_pocket::daemon::now_ms(), "msg": short(&v)}));
                    }
                    Some(cmd) = rx.recv() => {
                        let Some(sid) = session.clone() else { continue };
                        let (verb, rest) = cmd.split_once(' ').unwrap_or((cmd.as_str(), ""));
                        let msg = match verb {
                            "option" => json!({"type":"input","session_id":sid,"input":{"kind":"option","index":rest.trim().parse::<u32>().unwrap_or(0)}}),
                            "text" => json!({"type":"input","session_id":sid,"input":{"kind":"text","text":rest,"submit":true}}),
                            "key" => json!({"type":"input","session_id":sid,"input":{"kind":"key","key":rest.trim()}}),
                            "subscribe" => json!({"type":"subscribe","session_id":sid}),
                            "ack" => json!({"type":"ack","seq":last_seq}),
                            _ => continue,
                        };
                        println!("{}", json!({"t": agy_pocket::daemon::now_ms(), "sent": msg}));
                        phone.send(msg).await;
                    }
                }
            }
        }
        _ => eprintln!("usage: phone_sim pair URI CREDS | listen CREDS FIFO"),
    }
}
