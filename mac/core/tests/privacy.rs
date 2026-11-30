//! No recording under `mac/fixtures` may carry a user name or an e-mail
//! address: not in its files, and not on any screen its `output.bin` draws.
//! See `support/leak_scan.rs`. A new fixture directory is covered as soon as
//! it has an `output.bin`.

mod support;

use std::path::PathBuf;

use support::leak_scan::{fixture_dirs, scan_bytes, scan_fixture, PLACEHOLDERS};

fn root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../fixtures")
}

#[test]
fn no_recording_shows_a_user_name_or_an_email_address() {
    let dirs = fixture_dirs(&root());
    assert!(dirs.len() >= 12, "found {} fixtures", dirs.len());
    let mut report = Vec::new();
    for d in &dirs {
        let found = scan_fixture(d);
        if found.is_empty() {
            continue;
        }
        let name = d.strip_prefix(root()).unwrap_or(d).display().to_string();
        report.push(format!("{name}: {} finding(s)", found.len()));
        for f in found.iter().take(6) {
            report.push(format!("  {f}"));
        }
        if found.len() > 6 {
            report.push(format!("  ... and {} more", found.len() - 6));
        }
    }
    assert!(
        report.is_empty(),
        "personal data in the recordings (allowed names: {PLACEHOLDERS:?}):\n{}",
        report.join("\n")
    );
}

#[test]
fn the_scan_finds_names_and_addresses_without_repeating_them() {
    let flagged = |s: &str| !scan_bytes(s.as_bytes()).is_empty();
    // Names after /Users/ and -Users-.
    assert!(flagged("/Users/alice/src"));
    assert!(flagged("cd /private/tmp/x/-Users-jdoe-Documents"));
    // A name the bytes split with a cursor move, and one a row cut.
    assert!(flagged("-Users-jd\x1b[38;3H"));
    assert!(flagged("-Users-jd\n  oe-Documents"));
    // The placeholder, and the start of it while it is being drawn.
    for ok in [
        "/Users/user1/x",
        "-Users-user1-Documents",
        "-Users-us",
        "-Users-",
        "/Users/",
    ] {
        assert!(!flagged(ok), "{ok}");
    }
    assert!(flagged("-Users-user1x-Documents"));

    // Addresses: only example.com, and the start or a cut-off draw of it.
    for ok in [
        "nobody@example.com",
        "obody@example.comnob (Google AI Pro)",
        "nobody@exam",
        "@param",
        "npm i pkg@1.2.3",
    ] {
        assert!(!flagged(ok), "{ok}");
    }
    assert!(flagged("someone@mail.test (Pro)"));
    assert!(flagged("a.b@corp.example.org"));

    // A finding says what and where, not the text.
    let hits = scan_bytes(b"x -Users-jdoe-y someone@mail.test");
    assert_eq!(hits.len(), 2);
    for h in &hits {
        assert!(
            !h.what.contains("jdoe")
                && !h.what.contains("someone")
                && !h.what.contains("mail.test")
        );
    }
    assert!(
        hits[0].what.contains("4-character name"),
        "{}",
        hits[0].what
    );
    assert_eq!(hits[0].at, 2);
}
