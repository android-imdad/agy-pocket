//! Look for personal data in an agy recording: in every file of the fixture
//! directory, and on every screen `output.bin` draws.
//!
//! Scrubbing replaces whole strings, but agy sometimes streams a path in
//! pieces (`-Users-ab`, cursor moves, then `cd-Documents`), so a name can be
//! split in the bytes and still appear whole on screen. This scan knows no
//! names. It only knows the placeholders that are allowed, and flags:
//!
//! - `/Users/<word>` or `-Users-<word>` where `<word>` is not a placeholder
//!   (or the start of one, as a screen shows while a path is still being
//!   drawn, or the bytes hold before the next piece arrives);
//! - an e-mail address outside [`EMAIL_DOMAIN`] (again, a domain that is the
//!   start of it, or starts with it, counts: frames catch `obody@example.co`
//!   and `obody@example.comnob` mid-draw).
//!
//! Findings never repeat what was found: they give its length and where it
//! is, so a failing run in a public CI log does not publish the leak.
//!
//! Shared by `tests/privacy.rs` and `examples/scan_fixture.rs` (which
//! `mac/tools/capture/make-fixture.sh` runs on a new recording).

#![allow(dead_code)]

use std::path::{Path, PathBuf};

use agy_pocket_core::emulator::Emulator;

/// The only names allowed after `/Users/` and `-Users-`: what the scrubber
/// puts in place of the user name.
pub const PLACEHOLDERS: &[&str] = &["user1"];
/// The only e-mail domain allowed: the scrubber's `nobody@example.com`.
pub const EMAIL_DOMAIN: &str = "example.com";

/// Characters of a user name in a path.
fn name_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'.' || b == b'_'
}

fn local_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b"._%+-".contains(&b)
}

fn domain_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'.' || b == b'-'
}

/// What is wrong at one place, without the text itself.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Hit {
    /// Byte offset in the scanned text.
    pub at: usize,
    pub what: String,
}

/// Scan bytes (a file, or a screen's text) for names and addresses.
pub fn scan_bytes(b: &[u8]) -> Vec<Hit> {
    let mut hits = Vec::new();
    for marker in [&b"/Users/"[..], &b"-Users-"[..]] {
        let mut from = 0;
        while let Some(i) = find(&b[from..], marker).map(|i| i + from) {
            let start = i + marker.len();
            let len = b[start..].iter().take_while(|&&c| name_char(c)).count();
            let word = &b[start..start + len];
            let allowed = PLACEHOLDERS.iter().any(|p| p.as_bytes().starts_with(word));
            if !allowed {
                let shown = String::from_utf8_lossy(marker);
                hits.push(Hit {
                    at: i,
                    what: format!(
                        "`{shown}` and a {len}-character name that is not a placeholder (`{shown}{}`)",
                        "*".repeat(len)
                    ),
                });
            }
            from = start;
        }
    }
    for (i, _) in b.iter().enumerate().filter(|(_, &c)| c == b'@') {
        let local = b[..i].iter().rev().take_while(|&&c| local_char(c)).count();
        let domain = &b[i + 1..];
        let dlen = domain.iter().take_while(|&&c| domain_char(c)).count();
        let domain = &domain[..dlen];
        // `@param`, `pkg@1.2`: no address.
        if local == 0 || !domain.first().is_some_and(|c| c.is_ascii_alphabetic()) {
            continue;
        }
        let d = String::from_utf8_lossy(domain).to_ascii_lowercase();
        if d.starts_with(EMAIL_DOMAIN) || EMAIL_DOMAIN.starts_with(d.as_str()) {
            continue;
        }
        hits.push(Hit {
            at: i - local,
            what: format!(
                "an e-mail address outside {EMAIL_DOMAIN} (`{}@{}`)",
                "*".repeat(local),
                "*".repeat(dlen)
            ),
        });
    }
    hits.sort_by_key(|h| h.at);
    hits
}

fn find(hay: &[u8], needle: &[u8]) -> Option<usize> {
    hay.windows(needle.len()).position(|w| w == needle)
}

/// Every file under `dir`, sorted.
fn files(dir: &Path) -> Vec<PathBuf> {
    let mut out = Vec::new();
    let mut todo = vec![dir.to_path_buf()];
    while let Some(d) = todo.pop() {
        for e in std::fs::read_dir(&d).unwrap().flatten() {
            let p = e.path();
            if p.is_dir() {
                todo.push(p);
            } else {
                out.push(p);
            }
        }
    }
    out.sort();
    out
}

/// Every fixture directory (one with an `output.bin`) under `root`.
pub fn fixture_dirs(root: &Path) -> Vec<PathBuf> {
    let mut dirs: Vec<PathBuf> = files(root)
        .into_iter()
        .filter(|p| p.file_name().is_some_and(|n| n == "output.bin"))
        .filter_map(|p| p.parent().map(Path::to_path_buf))
        .collect();
    dirs.sort();
    dirs
}

/// The terminal size a fixture was recorded at (`fixture.json`, else
/// `capture-meta.json`, else 120x40).
fn size(dir: &Path) -> (u16, u16) {
    let read = |name: &str| -> Option<serde_json::Value> {
        serde_json::from_str(&std::fs::read_to_string(dir.join(name)).ok()?).ok()
    };
    for (file, cols, rows) in [
        ("fixture.json", "/size/cols", "/size/rows"),
        ("capture-meta.json", "/cols", "/rows"),
    ] {
        if let Some(v) = read(file) {
            if let (Some(c), Some(r)) = (v.pointer(cols), v.pointer(rows)) {
                if let (Some(c), Some(r)) = (c.as_u64(), r.as_u64()) {
                    return (c as u16, r as u16);
                }
            }
        }
    }
    (120, 40)
}

/// Everything wrong in one fixture directory, one line each: every file
/// scanned as bytes, then `output.bin` replayed through the emulator with
/// the screen scanned after every output chunk of `timeline.jsonl` (an
/// unfinished synchronized frame is drawn too, so nothing waits out of
/// sight).
pub fn scan_fixture(dir: &Path) -> Vec<String> {
    let mut found = Vec::new();
    for f in files(dir) {
        let bytes = std::fs::read(&f).unwrap();
        let name = f.strip_prefix(dir).unwrap_or(&f).display().to_string();
        for h in scan_bytes(&bytes) {
            found.push(format!("{name} byte {}: {}", h.at, h.what));
        }
    }
    let data = std::fs::read(dir.join("output.bin")).unwrap();
    let timeline = std::fs::read_to_string(dir.join("timeline.jsonl")).unwrap_or_default();
    let mut chunks: Vec<(usize, usize)> = timeline
        .lines()
        .filter_map(|l| serde_json::from_str::<serde_json::Value>(l).ok())
        .filter(|v| v["kind"] == "out")
        .filter_map(|v| Some((v["off"].as_u64()? as usize, v["len"].as_u64()? as usize)))
        .collect();
    if chunks.is_empty() {
        chunks.push((0, data.len()));
    }
    let (cols, rows) = size(dir);
    let mut emu = Emulator::new(cols, rows, false);
    let mut frames = 0;
    for (n, (off, len)) in chunks.iter().enumerate() {
        let end = (off + len).min(data.len());
        emu.feed(&data[(*off).min(end)..end]);
        emu.flush_sync(true);
        frames += 1;
        let screen = emu.rows_text().join("\n");
        for h in scan_bytes(screen.as_bytes()) {
            let row = screen[..h.at].matches('\n').count();
            found.push(format!(
                "screen after output chunk {} (output.bin bytes {off}..{end}), row {row}: {}",
                n + 1,
                h.what
            ));
        }
    }
    assert!(frames > 0);
    found
}
