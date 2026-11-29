//! The helper makes no outbound connections and has no telemetry: no HTTP
//! client or telemetry crate may enter the dependency tree (normal or dev).

const BANNED: &[&str] = &[
    // HTTP clients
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
    "self_update",
    "update-informer",
];

fn banned_in(lock: &str) -> Vec<String> {
    lock.lines()
        .filter_map(|l| l.strip_prefix("name = \""))
        .filter_map(|l| l.strip_suffix('"'))
        .filter(|n| {
            BANNED.contains(n) || n.starts_with("sentry-") || n.starts_with("opentelemetry-")
        })
        .map(String::from)
        .collect()
}

#[test]
fn no_http_client_or_telemetry_crates() {
    let lock = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../Cargo.lock");
    let text = std::fs::read_to_string(&lock).expect("Cargo.lock");
    assert!(
        text.matches("[[package]]").count() > 50,
        "parsed the real lockfile"
    );
    let bad = banned_in(&text);
    assert!(
        bad.is_empty(),
        "banned crates in the dependency tree: {bad:?}"
    );
}

#[test]
fn the_check_catches_a_banned_crate() {
    let lock = "[[package]]\nname = \"tokio\"\n\n[[package]]\nname = \"reqwest\"\n\n[[package]]\nname = \"sentry-core\"\n";
    assert_eq!(banned_in(lock), ["reqwest", "sentry-core"]);
}
