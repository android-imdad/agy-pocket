//! The update check: one HTTPS GET to `api.github.com`, the only outbound
//! connection the Mac helper makes besides its replies to paired phones.
//!
//! The request has a `User-Agent: agy-pocket/<version>` and an
//! `Accept: application/vnd.github+json` header and nothing else of ours: no
//! cookies, no credentials, no query string, no identifiers. Redirects are
//! not followed, proxies from the environment are not used, and the
//! certificate is checked against the Mozilla roots built into
//! `webpki-roots`. This is the only module that uses an HTTP client (the
//! dependency test checks it). The decisions live in
//! [`agy_pocket_core::update`].

use std::time::Duration;

use agy_pocket_core::update::{self, CheckResult, Version, LATEST_URL, MAX_REPLY_BYTES};
use ureq::tls::{RootCerts, TlsConfig, TlsProvider};
use ureq::Agent;

/// The whole request, from DNS to the last byte of the reply.
pub const TIMEOUT: Duration = Duration::from_secs(20);
pub const ACCEPT: &str = "application/vnd.github+json";

pub fn user_agent() -> String {
    format!("agy-pocket/{}", env!("CARGO_PKG_VERSION"))
}

fn agent(roots: RootCerts) -> Agent {
    Agent::config_builder()
        .https_only(true)
        // HTTPS_PROXY and friends would send the request to another host.
        .proxy(None)
        .max_redirects(0)
        .http_status_as_error(false)
        .timeout_global(Some(TIMEOUT))
        .user_agent(user_agent())
        .accept(ACCEPT)
        // No compression features are built in; send no Accept-Encoding.
        .accept_encoding("")
        .max_idle_connections(0)
        .tls_config(
            TlsConfig::builder()
                .provider(TlsProvider::Rustls)
                .root_certs(roots)
                .build(),
        )
        .build()
        .into()
}

fn describe(e: &ureq::Error) -> String {
    match e {
        ureq::Error::Timeout(_) => "GitHub did not answer in time".into(),
        ureq::Error::HostNotFound => "api.github.com could not be found (no network?)".into(),
        ureq::Error::Io(e) => format!("api.github.com could not be reached ({e})"),
        e => format!("the request to api.github.com failed ({e})"),
    }
}

fn fetch(agent: &Agent, url: &str, current: &Version) -> CheckResult {
    let mut reply = match agent.get(url).call() {
        Ok(r) => r,
        Err(e) => return CheckResult::Failed(describe(&e)),
    };
    let status = reply.status().as_u16();
    if status != 200 {
        return update::evaluate(current, status, &[]);
    }
    match reply
        .body_mut()
        .with_config()
        .limit(MAX_REPLY_BYTES)
        .read_to_vec()
    {
        Ok(body) => update::evaluate(current, status, &body),
        Err(e) => CheckResult::Failed(describe(&e)),
    }
}

/// Ask GitHub for the latest release and compare it with this build.
/// Blocking; run it off the main thread.
pub fn check() -> CheckResult {
    fetch(&agent(RootCerts::WebPki), LATEST_URL, &Version::current())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::sync::{mpsc, Arc};

    use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};

    const PATH: &str = "/repos/android-imdad/agy-pocket/releases/latest";

    /// A one-shot local HTTPS server: answers one request with `reply` and
    /// hands back the request head it got.
    fn serve_once(
        reply: String,
    ) -> (
        String,
        ureq::tls::Certificate<'static>,
        mpsc::Receiver<String>,
    ) {
        let key = rcgen::KeyPair::generate_for(&rcgen::PKCS_ECDSA_P256_SHA256).unwrap();
        let params = rcgen::CertificateParams::new(vec!["127.0.0.1".to_string()]).unwrap();
        let cert = params.self_signed(&key).unwrap();
        let cert_der = cert.der().to_vec();
        let config = rustls::ServerConfig::builder_with_provider(Arc::new(
            rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![CertificateDer::from(cert_der.clone())],
            PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der())),
        )
        .unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {
            let (tcp, _) = listener.accept().unwrap();
            let conn = rustls::ServerConnection::new(Arc::new(config)).unwrap();
            let mut tls = rustls::StreamOwned::new(conn, tcp);
            let mut head = Vec::new();
            let mut byte = [0u8; 1];
            while !head.ends_with(b"\r\n\r\n") {
                if tls.read(&mut byte).unwrap_or(0) == 0 {
                    break;
                }
                head.push(byte[0]);
            }
            let _ = tls.write_all(reply.as_bytes());
            let _ = tls.flush();
            tls.conn.send_close_notify();
            let _ = tls.flush();
            let _ = tx.send(String::from_utf8_lossy(&head).into_owned());
        });
        (
            format!("https://127.0.0.1:{port}{PATH}"),
            ureq::tls::Certificate::from_der(&cert_der).to_owned(),
            rx,
        )
    }

    fn response(status: &str, extra_headers: &str, body: &str) -> String {
        format!(
            "HTTP/1.1 {status}\r\ncontent-type: application/json\r\n{extra_headers}content-length: {}\r\nconnection: close\r\n\r\n{body}",
            body.len()
        )
    }

    fn run(reply: String, current: &str) -> (CheckResult, String) {
        let (url, cert, head) = serve_once(reply);
        let agent = agent(RootCerts::new_with_certs(&[cert]));
        let result = fetch(&agent, &url, &Version::parse(current).unwrap());
        let head = head
            .recv_timeout(Duration::from_secs(5))
            .unwrap_or_default();
        (result, head)
    }

    const RELEASE: &str = r#"{"tag_name":"v0.2.0","html_url":"https://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0","draft":false,"prerelease":false,"name":"agy-pocket 0.2.0"}"#;

    #[test]
    fn the_request_carries_only_the_two_headers() {
        let (result, head) = run(response("200 OK", "set-cookie: a=b\r\n", RELEASE), "0.1.0");
        assert!(matches!(result, CheckResult::Available(_)), "{result:?}");
        let mut lines = head.split("\r\n").filter(|l| !l.is_empty());
        assert_eq!(lines.next(), Some(format!("GET {PATH} HTTP/1.1").as_str()));
        let mut headers: Vec<(String, String)> = lines
            .map(|l| {
                let (k, v) = l.split_once(':').expect("header line");
                (k.trim().to_ascii_lowercase(), v.trim().to_string())
            })
            .collect();
        headers.sort();
        let port = head
            .lines()
            .find_map(|l| {
                l.to_ascii_lowercase()
                    .strip_prefix("host: ")
                    .map(String::from)
            })
            .expect("host header");
        assert_eq!(
            headers,
            [
                ("accept".to_string(), ACCEPT.to_string()),
                ("host".to_string(), port),
                ("user-agent".to_string(), user_agent()),
            ],
            "nothing else: no cookie, authorization or encoding headers"
        );
        assert_eq!(
            user_agent(),
            format!("agy-pocket/{}", env!("CARGO_PKG_VERSION"))
        );
    }

    #[test]
    fn up_to_date_not_found_and_errors() {
        let (r, _) = run(response("200 OK", "", RELEASE), "0.2.0");
        assert!(matches!(r, CheckResult::UpToDate { .. }), "{r:?}");
        let (r, _) = run(
            response("404 Not Found", "", r#"{"message":"Not Found"}"#),
            "0.1.0",
        );
        assert_eq!(r, CheckResult::NoRelease);
        let (r, _) = run(response("403 Forbidden", "", "{}"), "0.1.0");
        assert_eq!(r, CheckResult::Failed("GitHub answered HTTP 403".into()));
    }

    #[test]
    fn redirects_are_not_followed() {
        let (r, _) = run(
            response(
                "301 Moved Permanently",
                "location: https://example.com/elsewhere\r\n",
                "",
            ),
            "0.1.0",
        );
        assert_eq!(r, CheckResult::Failed("GitHub answered HTTP 301".into()));
    }

    #[test]
    fn an_untrusted_certificate_fails() {
        let (url, _cert, _head) = serve_once(response("200 OK", "", RELEASE));
        // The real roots do not trust the test server's self-signed certificate.
        let r = fetch(
            &agent(RootCerts::WebPki),
            &url,
            &Version::parse("0.1.0").unwrap(),
        );
        assert!(matches!(r, CheckResult::Failed(_)), "{r:?}");
    }

    #[test]
    fn plain_http_is_refused() {
        let r = fetch(
            &agent(RootCerts::WebPki),
            "http://127.0.0.1:9/repos/android-imdad/agy-pocket/releases/latest",
            &Version::parse("0.1.0").unwrap(),
        );
        assert!(matches!(r, CheckResult::Failed(_)), "{r:?}");
    }
}
