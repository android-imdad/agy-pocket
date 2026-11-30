//! Print the `chat_snapshot` a phone gets for a recorded agy session.
//!
//! Replays a fixture's `output.bin` through the engine at its recorded
//! times, ticking every 10 ms as `tests/chat.rs` does, then prints the chat
//! as `chat_snapshot` parts, one JSON object per line: what the daemon sends
//! on a `subscribe` with `"chat": true`.
//!
//! The Android tests read the chat-session fixture's snapshot from
//! `android/app/src/test/resources/chat-session-snapshot.json`. Regenerate it
//! from `mac/` with:
//!
//! ```text
//! cargo run -q -p agy-pocket-core --example chat_snapshot -- \
//!     fixtures/agy-1.5.20/chat-session \
//!     > ../android/app/src/test/resources/chat-session-snapshot.json
//! ```

use std::path::PathBuf;

use agy_pocket_core::engine::Engine;

/// The session id in PROTOCOL.md's examples.
const SESSION_ID: &str = "4f1c2b9a7e6d5c4b3a291807f6e5d4c3";

fn main() {
    let dir = PathBuf::from(
        std::env::args()
            .nth(1)
            .expect("usage: chat_snapshot <fixture dir>"),
    );
    let data = std::fs::read(dir.join("output.bin")).expect("output.bin");
    let timeline = std::fs::read_to_string(dir.join("timeline.jsonl")).expect("timeline.jsonl");
    let chunks: Vec<(u64, usize, usize)> = timeline
        .lines()
        .map(|l| serde_json::from_str::<serde_json::Value>(l).expect("timeline line"))
        .filter(|v| v["kind"] == "out")
        .map(|v| {
            (
                v["t_ms"].as_u64().expect("t_ms"),
                v["off"].as_u64().expect("off") as usize,
                v["len"].as_u64().expect("len") as usize,
            )
        })
        .collect();

    let mut e = Engine::new(SESSION_ID, 120, 40, false);
    let mut now = 0;
    for (t, off, len) in chunks {
        while now + 10 <= t {
            now += 10;
            e.on_tick(now);
        }
        now = now.max(t);
        e.on_output(&data[off..off + len], now);
    }
    let end = now + 3000;
    while now < end {
        now += 10;
        e.on_tick(now);
    }
    for part in e.chat_snapshot() {
        println!("{}", serde_json::to_string(&part).expect("serialises"));
    }
}
