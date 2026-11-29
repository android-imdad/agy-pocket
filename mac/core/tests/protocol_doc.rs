//! Every JSON example in protocol/PROTOCOL.md must parse as the Rust type for
//! its message, and serialise back to the same JSON (field names and enum
//! spellings match the spec).

use agy_pocket_core::protocol::{LocalMsg, PhoneMsg, ServerMsg};
use serde_json::Value;

fn examples() -> Vec<Value> {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../protocol/PROTOCOL.md");
    let doc = std::fs::read_to_string(path).unwrap();
    let mut out = Vec::new();
    let mut in_json = false;
    let mut block = String::new();
    for line in doc.lines() {
        if line.trim() == "```json" {
            in_json = true;
            block.clear();
        } else if in_json && line.trim() == "```" {
            in_json = false;
            // A block holds one object, or one object per line.
            match serde_json::from_str::<Value>(&block) {
                Ok(v) => out.push(v),
                Err(_) => {
                    for l in block.lines().filter(|l| !l.trim().is_empty()) {
                        out.push(
                            serde_json::from_str(l)
                                .unwrap_or_else(|e| panic!("bad example {l}: {e}")),
                        );
                    }
                }
            }
        } else if in_json {
            block.push_str(line);
            block.push('\n');
        }
    }
    out
}

fn same(a: &Value, b: &Value) -> bool {
    // Optional fields may be omitted on one side and null on the other.
    match (a, b) {
        (Value::Object(x), Value::Object(y)) => {
            let keys: std::collections::BTreeSet<&String> = x.keys().chain(y.keys()).collect();
            keys.into_iter().all(|k| match (x.get(k), y.get(k)) {
                (Some(p), Some(q)) => same(p, q),
                (Some(Value::Null), None) | (None, Some(Value::Null)) => true,
                _ => false,
            })
        }
        (Value::Array(x), Value::Array(y)) => {
            x.len() == y.len() && x.iter().zip(y).all(|(p, q)| same(p, q))
        }
        _ => a == b,
    }
}

#[test]
fn every_example_matches_the_rust_types() {
    let examples = examples();
    assert!(examples.len() >= 20, "found {} examples", examples.len());
    let mut types = std::collections::BTreeSet::new();
    for ex in examples {
        let ty = ex["type"].as_str().unwrap().to_string();
        types.insert(ty.clone());
        let mut body = ex.clone();
        let back = match ty.as_str() {
            "pair" | "hello" | "ack" | "subscribe" | "unsubscribe" | "unpair" => {
                serde_json::to_value(serde_json::from_value::<PhoneMsg>(body).unwrap()).unwrap()
            }
            // Phone input carries a session id; the local-link input does not.
            "input" if body.get("session_id").is_some() => {
                serde_json::to_value(serde_json::from_value::<PhoneMsg>(body).unwrap()).unwrap()
            }
            "paired" | "welcome" | "error" | "unpaired" => {
                serde_json::to_value(serde_json::from_value::<ServerMsg>(body).unwrap()).unwrap()
            }
            _ => {
                let seq = body.as_object_mut().unwrap().remove("seq");
                let mut v = serde_json::to_value(
                    serde_json::from_value::<LocalMsg>(body)
                        .unwrap_or_else(|e| panic!("{ty}: {e}")),
                )
                .unwrap();
                if let Some(seq) = seq {
                    v.as_object_mut().unwrap().insert("seq".into(), seq);
                }
                v
            }
        };
        assert!(
            same(&back, &ex),
            "{ty} does not round-trip:\n doc:  {ex}\n rust: {back}"
        );
    }
    for ty in [
        "pair",
        "paired",
        "hello",
        "welcome",
        "error",
        "ack",
        "session_started",
        "state",
        "card",
        "card_resolved",
        "finished",
        "session_ended",
        "subscribe",
        "unsubscribe",
        "screen",
        "input",
        "wrapper_hello",
        "control",
        "pair_payload",
        "status",
        "ok",
        "unpair",
        "unpaired",
        "input_result",
    ] {
        assert!(types.contains(ty), "PROTOCOL.md has no example for {ty}");
    }
}
