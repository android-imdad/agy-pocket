//! The helper's only outbound connection is the update check to
//! `api.github.com` (`src/update_check.rs`). So exactly one HTTP client may
//! be in the dependency tree (normal or dev): `ureq`, with rustls. No other
//! HTTP client, no native TLS or OpenSSL, no telemetry, crash reporting,
//! analytics or self-updating crate. Only `src/update_check.rs` may use
//! `ureq`.

use std::path::{Path, PathBuf};

/// The one HTTP client allowed, and the crate it is split into.
const ALLOWED_HTTP_CLIENT: &str = "ureq";
const ALLOWED_HTTP_CLIENT_PARTS: &[&str] = &["ureq-proto"];
/// The module that may use it.
const UPDATE_MODULE: &str = "src/update_check.rs";

const HTTP_CLIENTS: &[&str] = &[
    "reqwest",
    "ureq",
    "hyper",
    "hyper-util",
    "isahc",
    "surf",
    "curl",
    "curl-sys",
    "attohttpc",
    "minreq",
    "http-req",
    "awc",
    "ehttp",
    "chttp",
    "async-h1",
    "h2",
    "h3",
    "quinn",
];

const BANNED: &[&str] = &[
    // TLS stacks other than rustls
    "native-tls",
    "openssl",
    "openssl-sys",
    // telemetry, crash reporting, analytics
    "sentry",
    "sentry-core",
    "opentelemetry",
    "opentelemetry-otlp",
    "opentelemetry_sdk",
    "tracing-opentelemetry",
    "datadog-apm",
    "posthog-rs",
    "segment",
    "mixpanel",
    "bugsnag",
    "rollbar",
    "newrelic",
    "honeycomb",
    "statsig",
    "amplitude",
    "metrics-exporter-prometheus",
    "prometheus",
    // self-updaters (the update check only links to the release page)
    "self_update",
    "update-informer",
];

struct Package {
    name: String,
    deps: Vec<String>,
}

/// The `[[package]]` entries of a Cargo.lock: names and dependency names.
fn packages(lock: &str) -> Vec<Package> {
    let mut out: Vec<Package> = Vec::new();
    let mut in_deps = false;
    for line in lock.lines() {
        if line == "[[package]]" {
            in_deps = false;
            continue;
        }
        if let Some(name) = line
            .strip_prefix("name = \"")
            .and_then(|l| l.strip_suffix('"'))
        {
            out.push(Package {
                name: name.to_string(),
                deps: Vec::new(),
            });
            continue;
        }
        if line == "dependencies = [" {
            in_deps = true;
            continue;
        }
        if in_deps {
            if line == "]" {
                in_deps = false;
            } else if let Some(p) = out.last_mut() {
                let dep = line.trim().trim_end_matches(',').trim_matches('"');
                // "name version" when several versions are in the tree.
                p.deps
                    .push(dep.split(' ').next().unwrap_or(dep).to_string());
            }
        }
    }
    out
}

fn http_clients_in(pkgs: &[Package]) -> Vec<String> {
    pkgs.iter()
        .map(|p| p.name.as_str())
        .filter(|n| HTTP_CLIENTS.contains(n))
        .map(String::from)
        .collect()
}

fn banned_in(pkgs: &[Package]) -> Vec<String> {
    pkgs.iter()
        .map(|p| p.name.as_str())
        .filter(|n| {
            BANNED.contains(n)
                || n.starts_with("sentry-")
                || n.starts_with("opentelemetry-")
                || (n.starts_with("ureq-") && !ALLOWED_HTTP_CLIENT_PARTS.contains(n))
        })
        .map(String::from)
        .collect()
}

fn real_lock() -> Vec<Package> {
    let lock = Path::new(env!("CARGO_MANIFEST_DIR")).join("../Cargo.lock");
    let text = std::fs::read_to_string(&lock).expect("Cargo.lock");
    let pkgs = packages(&text);
    assert!(pkgs.len() > 50, "parsed the real lockfile");
    pkgs
}

#[test]
fn ureq_is_the_only_http_client() {
    let pkgs = real_lock();
    assert_eq!(
        http_clients_in(&pkgs),
        [ALLOWED_HTTP_CLIENT],
        "exactly one HTTP client crate"
    );
}

#[test]
fn no_banned_crates() {
    let bad = banned_in(&real_lock());
    assert!(
        bad.is_empty(),
        "banned crates in the dependency tree: {bad:?}"
    );
}

#[test]
fn ureq_uses_rustls_and_only_the_helper_binary_depends_on_it() {
    let pkgs = real_lock();
    let ureq: Vec<&Package> = pkgs
        .iter()
        .filter(|p| p.name == ALLOWED_HTTP_CLIENT)
        .collect();
    assert_eq!(ureq.len(), 1, "one version of ureq");
    let deps = &ureq[0].deps;
    for want in ["rustls", "webpki-roots"] {
        assert!(deps.iter().any(|d| d == want), "ureq uses {want}: {deps:?}");
    }
    for unwanted in [
        "native-tls",
        "rustls-platform-verifier",
        "flate2",
        "cookie_store",
    ] {
        assert!(
            !deps.iter().any(|d| d == unwanted),
            "ureq is built without {unwanted}: {deps:?}"
        );
    }
    let users: Vec<&str> = pkgs
        .iter()
        .filter(|p| p.deps.iter().any(|d| d == ALLOWED_HTTP_CLIENT))
        .map(|p| p.name.as_str())
        .collect();
    assert_eq!(users, ["agy-pocket"], "who depends on ureq");
}

fn rust_files(dir: &Path, out: &mut Vec<PathBuf>) {
    for entry in std::fs::read_dir(dir).unwrap() {
        let path = entry.unwrap().path();
        if path.is_dir() {
            rust_files(&path, out);
        } else if path.extension().is_some_and(|e| e == "rs") {
            out.push(path);
        }
    }
}

#[test]
fn only_the_update_module_uses_ureq() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"));
    let mut files = Vec::new();
    for dir in ["src", "examples", "../core/src"] {
        rust_files(&root.join(dir), &mut files);
    }
    assert!(files.len() > 10, "found the sources");
    let users: Vec<String> = files
        .iter()
        .filter(|f| {
            std::fs::read_to_string(f)
                .unwrap()
                .lines()
                .filter(|l| !l.trim_start().starts_with("//"))
                .any(|l| l.contains("ureq"))
        })
        .map(|f| f.strip_prefix(root).unwrap().to_string_lossy().into_owned())
        .collect();
    assert_eq!(users, [UPDATE_MODULE]);
}

#[test]
fn the_checks_catch_offenders() {
    let lock = "[[package]]\nname = \"tokio\"\ndependencies = [\n \"bytes\",\n]\n\n\
                [[package]]\nname = \"reqwest\"\n\n\
                [[package]]\nname = \"ureq\"\ndependencies = [\n \"base64 0.23.1\",\n \"rustls\",\n]\n\n\
                [[package]]\nname = \"ureq-proto\"\n\n\
                [[package]]\nname = \"ureq-extra\"\n\n\
                [[package]]\nname = \"sentry-core\"\n";
    let pkgs = packages(lock);
    assert_eq!(http_clients_in(&pkgs), ["reqwest", "ureq"]);
    assert_eq!(banned_in(&pkgs), ["ureq-extra", "sentry-core"]);
    assert_eq!(pkgs[2].deps, ["base64", "rustls"]);
}
