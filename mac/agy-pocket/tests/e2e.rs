//! End-to-end: daemon + wrapper + fake agy + a pinned-TLS test phone.

mod common;

use std::collections::BTreeMap;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use agy_pocket::daemon::{self, Handle, Options};
use agy_pocket_core::uri::PairUri;
use common::Phone;
use serde_json::{json, Value};

const BIN: &str = env!("CARGO_BIN_EXE_agy-pocket");

fn fake_agy(dir: &Path) -> PathBuf {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/fake_agy.py");
    let dst = dir.join("agy");
    std::fs::copy(src, &dst).unwrap();
    std::fs::set_permissions(&dst, std::fs::Permissions::from_mode(0o755)).unwrap();
    dst
}

async fn start(dir: &Path, ttl_ms: u64) -> Handle {
    let mut opts = Options::new(dir.join("state"));
    opts.port = Some(0);
    opts.bind = Some("127.0.0.1".into());
    opts.mac_name = Some("Test Mac".into());
    opts.pair_ttl_ms = ttl_ms;
    daemon::start(opts).await.unwrap()
}

async fn pair(h: &Handle) -> (Phone, PairUri, String, String) {
    let (uri, _) = h.pair_payload();
    let p = PairUri::parse(&uri).unwrap();
    assert_eq!(p.addrs, [format!("127.0.0.1:{}", h.port())]);
    assert_eq!(p.fp, h.pin());
    let mut phone = Phone::connect(&p.addrs[0], &p.fp).await.unwrap();
    phone
        .send(json!({"type":"pair","v":1,"token":p.token,"device_name":"test phone"}))
        .await;
    let paired = phone.recv_type("paired").await;
    assert_eq!(paired["mac_name"], "Test Mac");
    let welcome = phone.recv_type("welcome").await;
    assert_eq!(welcome["v"], 1);
    let id = paired["device_id"].as_str().unwrap().to_string();
    let secret = paired["device_secret"].as_str().unwrap().to_string();
    assert_eq!(secret.len(), 43);
    (phone, p, id, secret)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn card_answered_from_phone() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (mut phone, p, device_id, secret) = pair(&h).await;
    let log = tmp.path().join("received");
    let agy = fake_agy(tmp.path());

    let mut child = tokio::process::Command::new(BIN)
        .args(["run", "--socket"])
        .arg(h.socket_path())
        .arg("--agy")
        .arg(&agy)
        .args(["--no-caffeinate", "--headless", "--size", "120x40", "--"])
        .arg(&log)
        .current_dir(tmp.path())
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .spawn()
        .unwrap();

    let started = phone.recv_type("session_started").await;
    let sid = started["session"]["id"].as_str().unwrap().to_string();
    let project = tmp
        .path()
        .file_name()
        .unwrap()
        .to_string_lossy()
        .into_owned();
    assert_eq!(started["session"]["project"], project.as_str());
    assert!(started["session"]["cwd"]
        .as_str()
        .unwrap()
        .ends_with(&project));
    assert_eq!(started["session"]["state"], "starting");
    phone
        .send(json!({"type":"subscribe","session_id":sid}))
        .await;

    let card = phone.recv_type("card").await;
    assert_eq!(card["session_id"], sid.as_str());
    let c = &card["card"];
    assert_eq!(c["kind"], "command");
    assert_eq!(c["question"], "Run this command?");
    assert_eq!(
        c["detail"],
        json!(["Requesting permission for:", "   echo hi"])
    );
    assert_eq!(
        c["options"][1],
        json!({"index":2,"label":"No, cancel","highlighted":false,"write_in":false})
    );
    let screen = phone.seen.iter().find(|m| m["type"] == "screen").cloned();
    let screen = match screen {
        Some(s) => s,
        None => phone.recv_type("screen").await,
    };
    assert_eq!(screen["rows"], 40);
    assert_eq!(screen["lines"].as_array().unwrap().len(), 40);

    // Deny with the "No" digit.
    phone
        .send(json!({"type":"input","session_id":sid,"input":{"kind":"option","index":2}}))
        .await;
    let resolved = phone.recv_type("card_resolved").await;
    assert_eq!(resolved["card_id"], c["id"]);
    phone.recv_type("finished").await;
    let ended = phone.recv_type("session_ended").await;
    assert_eq!(ended["exit_code"], 3);
    let status = child.wait().await.unwrap();
    assert_eq!(status.code(), Some(3), "exit code passes through");
    assert_eq!(
        std::fs::read(&log).unwrap(),
        b"2",
        "agy got exactly the digit"
    );

    // Events carry increasing seq numbers.
    let seqs: Vec<u64> = phone
        .seen
        .iter()
        .filter_map(|m| m["seq"].as_u64())
        .collect();
    assert!(seqs.windows(2).all(|w| w[0] < w[1]), "{seqs:?}");
    let last = *seqs.last().unwrap();

    // Reconnect without ack: everything queued is replayed after welcome.
    drop(phone);
    let mut again = Phone::connect(&p.addrs[0], &p.fp).await.unwrap();
    again
        .send(json!({"type":"hello","v":1,"device_id":device_id,"secret":secret}))
        .await;
    let welcome = again.recv_type("welcome").await;
    assert_eq!(welcome["sessions"], json!([]), "session is over");
    let epoch = welcome["epoch"].as_str().unwrap().to_string();
    let replay = again.recv_type("session_ended").await;
    assert_eq!(replay["seq"], last);
    again.send(json!({"type":"ack","seq":last})).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    drop(again);

    // After the ack (and with a matching epoch), nothing is replayed.
    let mut third = Phone::connect(&p.addrs[0], &p.fp).await.unwrap();
    third.send(json!({"type":"hello","v":1,"device_id":device_id,"secret":secret,"epoch":epoch,"ack":last})).await;
    third.recv_type("welcome").await;
    assert!(
        third.recv(Duration::from_millis(300)).await.is_none(),
        "{:?}",
        third.seen
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn revoked_device_is_rejected() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (mut phone, p, device_id, secret) = pair(&h).await;
    assert!(h
        .devices()
        .iter()
        .any(|d| d.device_id == device_id && d.connected));
    assert!(h.revoke(&device_id).unwrap());
    let err = phone.recv_type("error").await;
    assert_eq!(err["code"], "revoked");
    assert!(
        phone.recv(Duration::from_secs(2)).await.is_none(),
        "socket closed"
    );

    let mut again = Phone::connect(&p.addrs[0], &p.fp).await.unwrap();
    again
        .send(json!({"type":"hello","v":1,"device_id":device_id,"secret":secret}))
        .await;
    let err = again.recv_type("error").await;
    assert_eq!(err["code"], "auth_failed");
    assert!(h.devices().is_empty());
    let stored = std::fs::read_to_string(tmp.path().join("state/devices.json")).unwrap();
    assert!(!stored.contains(&device_id));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pairing_token_is_single_use() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (_phone, p, _, _) = pair(&h).await;
    let mut second = Phone::connect(&p.addrs[0], &p.fp).await.unwrap();
    second
        .send(json!({"type":"pair","v":1,"token":p.token,"device_name":"thief"}))
        .await;
    assert_eq!(second.recv_type("error").await["code"], "token_used");
    assert_eq!(h.devices().len(), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pairing_token_expires() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 200).await;
    let (uri, _) = h.pair_payload();
    let p = PairUri::parse(&uri).unwrap();
    tokio::time::sleep(Duration::from_millis(300)).await;
    let mut phone = Phone::connect(&p.addrs[0], &p.fp).await.unwrap();
    phone
        .send(json!({"type":"pair","v":1,"token":p.token,"device_name":"late"}))
        .await;
    assert_eq!(phone.recv_type("error").await["code"], "token_expired");
    assert!(h.devices().is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn wrong_pin_bad_path_and_rate_limit() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let addr = format!("127.0.0.1:{}", h.port());
    let wrong = "A".repeat(43);
    assert!(
        Phone::connect(&addr, &wrong).await.is_err(),
        "pin mismatch must fail the TLS handshake"
    );
    assert!(Phone::connect_path(&addr, h.pin(), "/other").await.is_err());

    for _ in 0..10 {
        let mut ph = Phone::connect(&addr, h.pin()).await.unwrap();
        ph.send(json!({"type":"hello","v":1,"device_id":"d_nope","secret":"x"}))
            .await;
        assert_eq!(ph.recv_type("error").await["code"], "auth_failed");
    }
    let mut ph = Phone::connect(&addr, h.pin()).await.unwrap();
    let (uri, _) = h.pair_payload();
    let p = PairUri::parse(&uri).unwrap();
    ph.send(json!({"type":"pair","v":1,"token":p.token,"device_name":"x"}))
        .await;
    assert_eq!(
        ph.recv_type("error").await["code"],
        "rate_limited",
        "blocked even with a valid token"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn control_socket_commands() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let dir = tmp.path().join("state");
    let out = tokio::process::Command::new(BIN)
        .args(["pair", "--dir"])
        .arg(&dir)
        .output()
        .await
        .unwrap();
    assert!(out.status.success());
    let text = String::from_utf8_lossy(&out.stdout);
    let uri = text
        .lines()
        .find(|l| l.starts_with("agypocket://"))
        .unwrap();
    assert_eq!(PairUri::parse(uri).unwrap().fp, h.pin());
    let out = tokio::process::Command::new(BIN)
        .args(["status", "--dir"])
        .arg(&dir)
        .output()
        .await
        .unwrap();
    let v: Value = serde_json::from_slice(&out.stdout).unwrap();
    assert_eq!(v["type"], "status");
    assert_eq!(v["port"], h.port());
    assert_eq!(
        std::fs::metadata(h.socket_path())
            .unwrap()
            .permissions()
            .mode()
            & 0o777,
        0o600
    );
    assert_eq!(
        std::fs::metadata(&dir).unwrap().permissions().mode() & 0o777,
        0o700
    );
    // A second daemon on the same directory refuses to start.
    let mut opts = Options::new(dir);
    opts.port = Some(0);
    opts.bind = Some("127.0.0.1".into());
    assert!(daemon::start(opts).await.is_err());
}

fn env_of(json_path: &Path) -> BTreeMap<String, String> {
    serde_json::from_str(&std::fs::read_to_string(json_path).unwrap()).unwrap()
}

/// The environment we give the wrapper, including variables a harness or
/// an AI agent sets. agy must see exactly this.
fn test_env() -> BTreeMap<String, String> {
    let mut env = BTreeMap::new();
    for (k, v) in [
        ("PATH", "/usr/bin:/bin"),
        ("HOME", "/tmp/agy-pocket-home"),
        ("LANG", "en_US.UTF-8"),
        ("TERM", "xterm-ghostty"),
        ("TERM_PROGRAM", "ghostty"),
        ("AI_AGENT", "test-agent"),
        ("CLAUDECODE", "1"),
        ("WEIRD", "a=b c\td"),
    ] {
        env.insert(k.to_string(), v.to_string());
    }
    env
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn environment_passes_through_unchanged() {
    let tmp = tempfile::tempdir().unwrap();
    let agy = fake_agy(tmp.path());
    let h = start(tmp.path(), 600_000).await;

    // Baseline: the fake agy started directly with the same environment.
    // (The python launcher and macOS may add their own variables, such as
    // SDKROOT or __CF_USER_TEXT_ENCODING; those appear here too.)
    let base = tmp.path().join("env-base.json");
    let status = tokio::process::Command::new(&agy)
        .env_clear()
        .envs(test_env())
        .arg("--env")
        .arg(&base)
        .status()
        .await
        .unwrap();
    assert!(status.success());
    let baseline = env_of(&base);
    for (k, v) in test_env() {
        assert_eq!(baseline.get(&k), Some(&v), "{k}");
    }

    // Wrapped (daemon reachable).
    let wrapped = tmp.path().join("env-wrapped.json");
    let status = tokio::process::Command::new(BIN)
        .env_clear()
        .envs(test_env())
        .args(["run", "--no-caffeinate", "--headless", "--socket"])
        .arg(h.socket_path())
        .arg("--agy")
        .arg(&agy)
        .args(["--", "--env"])
        .arg(&wrapped)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .status()
        .await
        .unwrap();
    assert_eq!(status.code(), Some(0));
    assert_eq!(
        env_of(&wrapped),
        baseline,
        "wrapped run adds, removes or changes nothing"
    );

    // Fallback (no daemon): exec of the real agy, same environment.
    let direct = tmp.path().join("env-direct.json");
    let status = tokio::process::Command::new(BIN)
        .env_clear()
        .envs(test_env())
        .args(["run", "--socket"])
        .arg(tmp.path().join("missing.sock"))
        .arg("--agy")
        .arg(&agy)
        .args(["--", "--env"])
        .arg(&direct)
        .stdin(Stdio::null())
        .status()
        .await
        .unwrap();
    assert_eq!(status.code(), Some(0));
    assert_eq!(
        env_of(&direct),
        baseline,
        "fallback exec adds, removes or changes nothing"
    );
}

#[test]
fn falls_back_to_exec_without_daemon() {
    let out = std::process::Command::new(BIN)
        .args([
            "run",
            "--socket",
            "/nonexistent/daemon.sock",
            "--agy",
            "/bin/echo",
            "--",
            "hello",
            "--mode",
            "plan",
        ])
        .output()
        .unwrap();
    assert!(out.status.success());
    assert_eq!(String::from_utf8_lossy(&out.stdout), "hello --mode plan\n");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn runs_without_agy_ui_are_not_sessions() {
    let tmp = tempfile::tempdir().unwrap();
    let agy = fake_agy(tmp.path());
    let h = start(tmp.path(), 600_000).await;
    let (mut phone, _, _, _) = pair(&h).await;

    // A pipe on stdout: exec agy directly even though the daemon is up.
    let out = tokio::process::Command::new(BIN)
        .args(["run", "--socket"])
        .arg(h.socket_path())
        .args(["--agy", "/bin/echo", "--", "piped"])
        .output()
        .await
        .unwrap();
    assert_eq!(String::from_utf8_lossy(&out.stdout), "piped\n");

    // Wrapped, but agy exits without drawing its UI (like `agy --version`).
    let status = tokio::process::Command::new(BIN)
        .args(["run", "--no-caffeinate", "--headless", "--socket"])
        .arg(h.socket_path())
        .arg("--agy")
        .arg(&agy)
        .args(["--", "--env"])
        .arg(tmp.path().join("env.json"))
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .status()
        .await
        .unwrap();
    assert!(status.success());

    assert!(
        phone.recv(Duration::from_millis(500)).await.is_none(),
        "no session events: {:?}",
        phone.seen
    );
    assert!(h.sessions().is_empty());
}

/// A real terminal for the wrapper: the test holds the PTY master.
fn openpty(cols: u16, rows: u16) -> (std::fs::File, std::fs::File) {
    use std::os::fd::FromRawFd;
    let (mut m, mut s) = (-1, -1);
    let mut ws = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    let rc = unsafe {
        libc::openpty(
            &mut m,
            &mut s,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            &mut ws,
        )
    };
    assert_eq!(rc, 0);
    unsafe { (std::fs::File::from_raw_fd(m), std::fs::File::from_raw_fd(s)) }
}

fn termios(fd: &std::fs::File) -> libc::termios {
    use std::os::fd::AsRawFd;
    let mut t: libc::termios = unsafe { std::mem::zeroed() };
    assert_eq!(unsafe { libc::tcgetattr(fd.as_raw_fd(), &mut t) }, 0);
    t
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn terminal_size_resize_and_restore() {
    use std::io::Read;
    use std::os::fd::AsRawFd;
    let tmp = tempfile::tempdir().unwrap();
    let agy = fake_agy(tmp.path());
    let h = start(tmp.path(), 600_000).await;
    let (master, slave) = openpty(100, 30);
    let before = termios(&slave);
    // Drain everything the wrapper mirrors to "the terminal".
    let mut reader = master.try_clone().unwrap();
    std::thread::spawn(move || {
        let mut buf = [0u8; 4096];
        while matches!(reader.read(&mut buf), Ok(n) if n > 0) {}
    });

    let log = tmp.path().join("sizes");
    let mut child = tokio::process::Command::new(BIN)
        .args(["run", "--no-caffeinate", "--socket"])
        .arg(h.socket_path())
        .arg("--agy")
        .arg(&agy)
        .args(["--", "--winch"])
        .arg(&log)
        .stdin(Stdio::from(slave.try_clone().unwrap()))
        .stdout(Stdio::from(slave.try_clone().unwrap()))
        .stderr(Stdio::null())
        .spawn()
        .unwrap();

    // agy's PTY starts at the terminal's size.
    let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    while std::fs::read_to_string(&log)
        .map(|s| s.lines().count())
        .unwrap_or(0)
        < 1
    {
        assert!(
            tokio::time::Instant::now() < deadline,
            "fake agy never started"
        );
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert_eq!(std::fs::read_to_string(&log).unwrap(), "100x30\n");
    let raw = termios(&slave);
    assert_eq!(
        raw.c_lflag & libc::ICANON,
        0,
        "wrapper put the terminal in raw mode"
    );

    // Resize the terminal; the wrapper resizes agy's PTY on SIGWINCH.
    let ws = libc::winsize {
        ws_row: 25,
        ws_col: 90,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    assert_eq!(
        unsafe { libc::ioctl(master.as_raw_fd(), libc::TIOCSWINSZ, &ws) },
        0
    );
    unsafe { libc::kill(child.id().unwrap() as i32, libc::SIGWINCH) };

    let status = tokio::time::timeout(Duration::from_secs(15), child.wait())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(status.code(), Some(0));
    assert_eq!(std::fs::read_to_string(&log).unwrap(), "100x30\n90x25\n");
    let after = termios(&slave);
    assert_eq!(after.c_lflag, before.c_lflag, "terminal restored on exit");
    assert_eq!(after.c_iflag, before.c_iflag);
    assert_eq!(after.c_oflag, before.c_oflag);
}
