//! Scan agy recordings for a user name or an e-mail address before they are
//! committed: every file of each fixture directory, and every screen its
//! `output.bin` draws. The same scan as `tests/privacy.rs`.
//!
//! ```sh
//! cargo run -p agy-pocket-core --example scan_fixture -- FIXTURE_DIR...
//! ```
//!
//! Prints what it found (lengths and places, never the text) and exits 1 if
//! anything was found. `mac/tools/capture/make-fixture.sh` runs it.

#[path = "../tests/support/leak_scan.rs"]
mod leak_scan;

use std::path::Path;

fn main() {
    let dirs: Vec<String> = std::env::args().skip(1).collect();
    if dirs.is_empty() {
        eprintln!("usage: scan_fixture FIXTURE_DIR...");
        std::process::exit(2);
    }
    let mut bad = false;
    for d in &dirs {
        let dir = Path::new(d);
        if !dir.join("output.bin").is_file() {
            eprintln!("{d}: no output.bin");
            std::process::exit(2);
        }
        let found = leak_scan::scan_fixture(dir);
        if found.is_empty() {
            println!("{d}: clean");
            continue;
        }
        bad = true;
        eprintln!(
            "{d}: {} finding(s); allowed names: {:?}",
            found.len(),
            leak_scan::PLACEHOLDERS
        );
        for f in &found {
            eprintln!("  {f}");
        }
    }
    if bad {
        std::process::exit(1);
    }
}
