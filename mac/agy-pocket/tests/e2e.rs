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
    assert_eq!(
        welcome["addrs"],
        json!(p.addrs),
        "welcome repeats the addresses"
    );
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
        // --linger: agy logs everything typed for 1.5 s after the first
        // input, so a refused answer that typed anything would show.
        .args([
            "--no-caffeinate",
            "--headless",
            "--size",
            "120x40",
            "--",
            "--linger",
        ])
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

    // An answer without its card id is refused, and nothing is typed.
    phone
        .send(json!({"type":"input","session_id":sid,"input":{"kind":"option","index":2}}))
        .await;
    let err = phone.recv_type("error").await;
    assert_eq!(err["code"], "card_required");
    assert_eq!(err["session_id"], sid.as_str());

    // Deny with the "No" digit.
    phone
        .send(json!({"type":"input","session_id":sid,"input":{"kind":"option","index":2,"card_id":c["id"]}}))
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
        "agy got exactly the digit, nothing from the refused answer"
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

/// A fake agy that does not load CoreFoundation: a shell script that writes
/// the environment it got to the file named by its argument. The Python fake
/// agy loads CoreFoundation, which sets `__CF_USER_TEXT_ENCODING` itself, so
/// it can't tell whether agy-pocket added that variable.
fn env_dump_agy(dir: &Path) -> PathBuf {
    let p = dir.join("agy-env");
    std::fs::write(&p, "#!/bin/sh\n/usr/bin/env > \"$1\"\n").unwrap();
    std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
    p
}

fn env_lines(path: &Path) -> Vec<String> {
    let mut lines: Vec<String> = std::fs::read_to_string(path)
        .unwrap()
        .lines()
        .map(String::from)
        .collect();
    lines.sort();
    lines
}

/// agy gets the environment agy-pocket was started with, exactly, even though
/// macOS frameworks in agy-pocket set `__CF_USER_TEXT_ENCODING` (or rewrite a
/// value that names another user) before `main` runs.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn environment_passes_through_exactly() {
    let tmp = tempfile::tempdir().unwrap();
    let agy = env_dump_agy(tmp.path());
    let h = start(tmp.path(), 600_000).await;
    let cf = "__CF_USER_TEXT_ENCODING";
    for (round, extra) in [None, Some((cf, "0x0:0x8000100:0x0"))].iter().enumerate() {
        let mut env = test_env();
        if let Some((k, v)) = extra {
            env.insert(k.to_string(), v.to_string());
        }
        let base = tmp.path().join(format!("base-{round}"));
        let status = tokio::process::Command::new(&agy)
            .env_clear()
            .envs(&env)
            .arg(&base)
            .status()
            .await
            .unwrap();
        assert!(status.success());
        let baseline = env_lines(&base);
        assert_eq!(
            baseline.iter().any(|l| l.starts_with(cf)),
            extra.is_some(),
            "the shell script adds no CoreFoundation variable: {baseline:?}"
        );

        let wrapped = tmp.path().join(format!("wrapped-{round}"));
        let status = tokio::process::Command::new(BIN)
            .env_clear()
            .envs(&env)
            .args(["run", "--no-caffeinate", "--headless", "--socket"])
            .arg(h.socket_path())
            .arg("--agy")
            .arg(&agy)
            .arg("--")
            .arg(&wrapped)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .status()
            .await
            .unwrap();
        assert_eq!(status.code(), Some(0));
        assert_eq!(env_lines(&wrapped), baseline, "in the PTY, round {round}");

        let direct = tmp.path().join(format!("direct-{round}"));
        let status = tokio::process::Command::new(BIN)
            .env_clear()
            .envs(&env)
            .args(["run", "--socket"])
            .arg(tmp.path().join("missing.sock"))
            .arg("--agy")
            .arg(&agy)
            .arg("--")
            .arg(&direct)
            .stdin(Stdio::null())
            .status()
            .await
            .unwrap();
        assert_eq!(status.code(), Some(0));
        assert_eq!(env_lines(&direct), baseline, "exec fallback, round {round}");
    }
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
    // PENDIN and FLUSHO are state the kernel keeps, not modes. macOS sets PENDIN
    // when canonical mode comes back and clears it on the next read; whether the
    // wrapper's stdin thread reads again before the process exits is timing.
    let state = libc::PENDIN | libc::FLUSHO;
    assert_eq!(
        after.c_lflag & !state,
        before.c_lflag & !state,
        "terminal restored on exit"
    );
    assert_eq!(after.c_iflag, before.c_iflag);
    assert_eq!(after.c_oflag, before.c_oflag);
}

/// The wrapper on the fake agy, headless at 120x40, in `cwd`.
fn wrapper(
    socket: &Path,
    agy: &Path,
    cwd: &Path,
    args: &[&std::ffi::OsStr],
) -> tokio::process::Child {
    tokio::process::Command::new(BIN)
        .args(["run", "--socket"])
        .arg(socket)
        .arg("--agy")
        .arg(agy)
        .args(["--no-caffeinate", "--headless", "--size", "120x40", "--"])
        .args(args)
        .current_dir(cwd)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .unwrap()
}

fn answer(sid: &str, index: u32, card_id: &str) -> Value {
    json!({"type":"input","session_id":sid,"input":{"kind":"option","index":index,"card_id":card_id}})
}

/// Apply a `chat_*` message to a phone's copy of the chat, the way the app
/// does, checking that ids are not appended twice and updates name a
/// message the phone has.
fn apply_chat(chat: &mut Vec<Value>, m: &Value) {
    match m["type"].as_str() {
        Some("chat_snapshot") => {
            if m["part"] == 0 {
                chat.clear();
            }
            chat.extend(m["messages"].as_array().unwrap().iter().cloned());
        }
        Some("chat_append") => {
            for x in m["messages"].as_array().unwrap() {
                assert!(
                    chat.iter().all(|c| c["id"] != x["id"]),
                    "appended twice: {x}"
                );
                chat.push(x.clone());
            }
        }
        Some("chat_update") => {
            let id = &m["message"]["id"];
            let at = chat
                .iter()
                .position(|c| &c["id"] == id)
                .unwrap_or_else(|| panic!("update of a message the phone lacks: {m}"));
            chat[at] = m["message"].clone();
        }
        _ => {}
    }
}

/// Read messages into `chat` until it is `want`.
async fn chat_until(phone: &mut Phone, chat: &mut Vec<Value>, want: &Value) {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(20);
    while json!(chat) != *want {
        let left = deadline.saturating_duration_since(tokio::time::Instant::now());
        let Some(m) = phone.recv(left).await else {
            panic!("the chat never became {want}; it is {}", json!(chat));
        };
        apply_chat(chat, &m);
    }
}

fn subscribe_chat(sid: &str) -> Value {
    json!({"type":"subscribe","session_id":sid,"chat":true})
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn the_chat_view_reaches_the_phones_that_ask_for_it() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (mut chatty, ..) = pair(&h).await;
    let (mut plain, ..) = pair(&h).await;
    let welcome = chatty.seen.iter().find(|m| m["type"] == "welcome").unwrap();
    assert_eq!(welcome["features"], json!(["chat", "panel", "commands"]));
    let log = tmp.path().join("prompt");
    let agy = fake_agy(tmp.path());
    let mut child = wrapper(
        h.socket_path(),
        &agy,
        tmp.path(),
        &["--chat".as_ref(), log.as_os_str()],
    );
    let sid = chatty.recv_type("session_started").await["session"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    plain.recv_type("session_started").await;
    chatty.send(subscribe_chat(&sid)).await;
    plain
        .send(json!({"type":"subscribe","session_id":sid}))
        .await;

    // The first turn: the snapshot on subscribe, then changes as it streams.
    let mut chat = Vec::new();
    let turn1 = json!([
        {"id":1,"kind":"user","text":"Say hi"},
        {"id":2,"kind":"agent","text":"Hi! I am **fake**."},
        {"id":3,"kind":"tool","name":"Bash","args":"echo hi","status":"done","output":[]},
        {"id":4,"kind":"agent","text":"Done."},
    ]);
    chat_until(&mut chatty, &mut chat, &turn1).await;
    let first = chatty
        .seen
        .iter()
        .find(|m| m["type"].as_str().is_some_and(|t| t.starts_with("chat_")))
        .unwrap();
    assert_eq!(first["type"], "chat_snapshot", "a snapshot comes first");
    assert_eq!(first["part"], 0);

    // The phone's prompt starts a second turn, which arrives as changes.
    chatty
        .send(json!({"type":"input","session_id":sid,"input":{"kind":"text","text":"next","submit":true}}))
        .await;
    let mut turn2 = turn1.as_array().unwrap().clone();
    turn2.push(json!({"id":5,"kind":"user","text":"next"}));
    turn2.push(json!({"id":6,"kind":"agent","text":"Second reply."}));
    let turn2 = json!(turn2);
    let before = chatty.seen.len();
    chat_until(&mut chatty, &mut chat, &turn2).await;
    let types: Vec<&str> = chatty.seen[before..]
        .iter()
        .filter_map(|m| m["type"].as_str())
        .filter(|t| t.starts_with("chat_"))
        .collect();
    assert!(types.contains(&"chat_append"), "{types:?}");
    assert!(!types.contains(&"chat_snapshot"), "{types:?}");

    // Subscribing again sends the whole chat again.
    chatty.send(subscribe_chat(&sid)).await;
    let snap = chatty.recv_type("chat_snapshot").await;
    assert_eq!(snap["session_id"], sid.as_str());
    assert_eq!(
        (&snap["part"], &snap["more"], &snap["trimmed"]),
        (&json!(0), &json!(false), &json!(false))
    );
    assert_eq!(snap["messages"], turn2);
    assert!(
        !snap.to_string().contains("example.com"),
        "no header in the chat"
    );

    chatty
        .send(json!({"type":"input","session_id":sid,"input":{"kind":"key","key":"enter"}}))
        .await;
    chatty.recv_type("session_ended").await;
    assert_eq!(child.wait().await.unwrap().code(), Some(3));
    assert_eq!(std::fs::read_to_string(&log).unwrap(), "next");

    // The phone that did not ask got screens, and no chat.
    plain.recv_type("session_ended").await;
    assert!(plain.seen.iter().any(|m| m["type"] == "screen"));
    let chatter: Vec<&Value> = plain
        .seen
        .iter()
        .filter(|m| m["type"].as_str().is_some_and(|t| t.starts_with("chat")))
        .collect();
    assert!(chatter.is_empty(), "{chatter:?}");

    // The chat went with the session.
    chatty.send(subscribe_chat(&sid)).await;
    assert_eq!(chatty.recv_type("error").await["code"], "unknown_session");
}

fn text(sid: &str, text: &str) -> Value {
    json!({"type":"input","session_id":sid,"input":{"kind":"text","text":text,"submit":true}})
}

/// The next `panel` message for the session.
async fn next_panel(phone: &mut Phone, sid: &str) -> Value {
    let m = phone.recv_type("panel").await;
    assert_eq!(m["session_id"], sid);
    m["panel"].clone()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_panel_reaches_the_phone_and_text_closes_it_first() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (mut phone, ..) = pair(&h).await;
    // agy's built-in slash commands come with the welcome.
    let welcome = phone.seen.iter().find(|m| m["type"] == "welcome").unwrap();
    let commands = welcome["commands"].as_array().unwrap();
    assert_eq!(commands.len(), 50);
    assert_eq!(
        commands.iter().find(|c| c["name"] == "usage").unwrap(),
        &json!({"name":"usage","aliases":["quota"],"description":"View model quota usage"})
    );
    let log = tmp.path().join("typed");
    let agy = fake_agy(tmp.path());
    let mut child = wrapper(
        h.socket_path(),
        &agy,
        tmp.path(),
        &["--panel".as_ref(), log.as_os_str()],
    );
    let sid = phone.recv_type("session_started").await["session"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    // Subscribing says that no panel is open.
    phone.send(subscribe_chat(&sid)).await;
    assert_eq!(next_panel(&mut phone, &sid).await, Value::Null);

    phone.send(text(&sid, "/usage ")).await;
    let panel = next_panel(&mut phone, &sid).await;
    assert_eq!(panel["title"], "Models & Quota");
    assert_eq!(panel["rows"][0], "  Account: user1@example.com");
    assert_eq!(panel["scroll"], json!({"first":1,"last":12,"total":20}));
    assert_eq!(panel["hint"], "↑/↓ Scroll · pgup/pgdown Page · esc Close");
    // Subscribing again (here without the chat) sends the open panel.
    phone
        .send(json!({"type":"subscribe","session_id":sid}))
        .await;
    assert_eq!(next_panel(&mut phone, &sid).await, panel);

    // A message while it is open: Esc first, then the text in the box.
    phone.send(text(&sid, "hello")).await;
    assert_eq!(next_panel(&mut phone, &sid).await, Value::Null);
    phone.recv_type("session_ended").await;
    assert_eq!(child.wait().await.unwrap().code(), Some(3));
    assert_eq!(
        std::fs::read(&log).unwrap(),
        b"/usage \r\n\x1b\nhello\r",
        "nothing but Esc reached the panel"
    );
    assert!(
        !phone.seen.iter().any(|m| m["type"] == "error"),
        "{:?}",
        phone.seen
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn text_for_a_panel_that_stays_open_is_not_typed() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (mut phone, ..) = pair(&h).await;
    let log = tmp.path().join("typed");
    let agy = fake_agy(tmp.path());
    let mut child = wrapper(
        h.socket_path(),
        &agy,
        tmp.path(),
        &["--stuck-panel".as_ref(), log.as_os_str()],
    );
    let sid = phone.recv_type("session_started").await["session"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    phone.send(subscribe_chat(&sid)).await;
    assert_eq!(next_panel(&mut phone, &sid).await, Value::Null);
    phone.send(text(&sid, "/usage ")).await;
    assert!(next_panel(&mut phone, &sid).await.is_object());
    phone.send(text(&sid, "hello")).await;
    let err = phone.recv_type("error").await;
    assert_eq!(err["code"], "panel_open");
    assert_eq!(err["session_id"], sid.as_str());
    phone.recv_type("session_ended").await;
    assert_eq!(child.wait().await.unwrap().code(), Some(3));
    assert_eq!(
        std::fs::read(&log).unwrap(),
        b"/usage \r\n\x1b",
        "Esc, and none of the text"
    );
}

fn panel_action(sid: &str, action: &str, panel_id: &str) -> Value {
    json!({"type":"input","session_id":sid,"input":{"kind":"panel_action","action":action,"panel_id":panel_id}})
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_review_panel_takes_its_actions_from_the_phone() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (mut phone, ..) = pair(&h).await;
    let log = tmp.path().join("typed");
    let agy = fake_agy(tmp.path());
    let mut child = wrapper(
        h.socket_path(),
        &agy,
        tmp.path(),
        &["--review".as_ref(), log.as_os_str()],
    );
    let sid = phone.recv_type("session_started").await["session"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    phone.send(subscribe_chat(&sid)).await;
    let mut panel = next_panel(&mut phone, &sid).await;
    while panel.is_null() {
        panel = next_panel(&mut phone, &sid).await;
    }
    assert_eq!(panel["title"], "Action required (1 left)");
    assert_eq!(
        panel["actions"],
        json!([
            {"id":"y","label":"Approve"},
            {"id":"n","label":"Reject"},
            {"id":"shift+a","label":"Approve all"},
            {"id":"p","label":"Preview"}
        ])
    );
    assert_eq!(panel["close_label"], "Done");
    let id = panel["id"].as_str().unwrap().to_string();

    // Approve: the review gets a "y".
    phone.send(panel_action(&sid, "y", &id)).await;
    let marked = next_panel(&mut phone, &sid).await;
    assert!(
        marked["rows"][0].as_str().unwrap().contains('✓'),
        "{marked}"
    );
    assert_eq!(marked["id"], id.as_str(), "the same panel");
    // Another panel's id (the daemon refuses it) and a key this panel does
    // not list (the wrapper does): errors, nothing typed.
    phone.send(panel_action(&sid, "y", "p99")).await;
    let err = phone.recv_type("error").await;
    assert_eq!(
        (&err["code"], &err["session_id"]),
        (&json!("panel_stale"), &json!(sid))
    );
    phone.send(panel_action(&sid, "z", &id)).await;
    assert_eq!(phone.recv_type("error").await["code"], "panel_stale");
    // Close (Esc), then the old panel's action is refused.
    phone
        .send(json!({"type":"input","session_id":sid,"input":{"kind":"key","key":"esc"}}))
        .await;
    assert_eq!(next_panel(&mut phone, &sid).await, Value::Null);
    phone.send(panel_action(&sid, "n", &id)).await;
    assert_eq!(phone.recv_type("error").await["code"], "panel_stale");

    phone.recv_type("session_ended").await;
    assert_eq!(child.wait().await.unwrap().code(), Some(3));
    assert_eq!(
        std::fs::read(&log).unwrap(),
        b"y\x1b\n",
        "y, then Esc, and nothing after the panel closed"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn two_phones_answer_one_card_and_only_the_first_counts() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (mut first, ..) = pair(&h).await;
    let (mut second, ..) = pair(&h).await;
    let log = tmp.path().join("received");
    let agy = fake_agy(tmp.path());
    let mut child = wrapper(
        h.socket_path(),
        &agy,
        tmp.path(),
        &["--linger".as_ref(), log.as_os_str()],
    );

    let card = first.recv_type("card").await;
    let sid = card["session_id"].as_str().unwrap().to_string();
    let cid = card["card"]["id"].as_str().unwrap().to_string();
    assert_eq!(second.recv_type("card").await["card"]["id"], cid.as_str());

    // An answer naming a card that is not open is refused at once.
    second.send(answer(&sid, 1, "c999")).await;
    let err = second.recv_type("error").await;
    assert_eq!(err["code"], "card_stale");
    assert_eq!(err["session_id"], sid.as_str());
    assert_eq!(err["card_id"], "c999");

    // Both answer the open card; the first answer reaches the Mac first.
    first.send(answer(&sid, 2, &cid)).await;
    tokio::time::sleep(Duration::from_millis(30)).await;
    second.send(answer(&sid, 2, &cid)).await;
    let err = second.recv_type("error").await;
    assert_eq!(err["code"], "card_stale", "{err}");
    assert_eq!(err["card_id"], cid.as_str());

    let resolved = first.recv_type("card_resolved").await;
    assert_eq!(resolved["card_id"], cid.as_str());
    first.recv_type("session_ended").await;
    assert!(
        !first.seen.iter().any(|m| m["type"] == "error"),
        "the first answer was accepted: {:?}",
        first.seen
    );
    assert_eq!(child.wait().await.unwrap().code(), Some(3));
    assert_eq!(
        std::fs::read(&log).unwrap(),
        b"2",
        "agy received exactly one digit"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn unpair_forgets_the_phone_on_the_mac() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let (mut phone, p, device_id, secret) = pair(&h).await;
    let (mut other, ..) = pair(&h).await;
    assert_eq!(h.devices().len(), 2);

    phone.send(json!({"type":"unpair"})).await;
    phone.recv_type("unpaired").await;
    assert!(
        phone.recv(Duration::from_secs(2)).await.is_none(),
        "the daemon closes the connection"
    );
    assert!(h.devices().iter().all(|d| d.device_id != device_id));
    assert_eq!(h.devices().len(), 1, "the other phone stays paired");
    let stored = std::fs::read_to_string(tmp.path().join("state/devices.json")).unwrap();
    assert!(!stored.contains(&device_id));

    let mut again = Phone::connect(&p.addrs[0], &p.fp).await.unwrap();
    again
        .send(json!({"type":"hello","v":1,"device_id":device_id,"secret":secret}))
        .await;
    assert_eq!(again.recv_type("error").await["code"], "auth_failed");
    assert!(
        other.recv(Duration::from_millis(300)).await.is_none(),
        "nothing for the other phone: {:?}",
        other.seen
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn advertised_addresses_can_be_overridden_for_tests() {
    let tmp = tempfile::tempdir().unwrap();
    let fake = vec![
        "10.255.255.1:47348".to_string(),
        "100.101.102.103:47348".to_string(),
    ];
    let mut opts = Options::new(tmp.path().join("state"));
    opts.port = Some(0);
    opts.bind = Some("127.0.0.1".into());
    opts.mac_name = Some("Test Mac 2".into());
    opts.advertise = Some(fake.clone());
    let h = daemon::start(opts).await.unwrap();
    assert_eq!(h.advertised_addrs(), fake);
    let (uri, _) = h.pair_payload();
    let p = PairUri::parse(&uri).unwrap();
    assert_eq!(p.addrs, fake);
    assert_eq!(p.name, "Test Mac 2");

    let mut phone = Phone::connect(&format!("127.0.0.1:{}", h.port()), &p.fp)
        .await
        .unwrap();
    phone
        .send(json!({"type":"pair","v":1,"token":p.token,"device_name":"t"}))
        .await;
    assert_eq!(phone.recv_type("paired").await["mac_name"], "Test Mac 2");
    assert_eq!(phone.recv_type("welcome").await["addrs"], json!(fake));
}

/// A daemon in its own process, so a test can kill it.
struct DaemonProc {
    child: tokio::process::Child,
    port: u16,
    pin: String,
}

async fn spawn_daemon(dir: &Path) -> DaemonProc {
    use tokio::io::AsyncBufReadExt;
    let mut child = tokio::process::Command::new(BIN)
        .args(["daemon", "--dir"])
        .arg(dir)
        .args(["--port", "0", "--bind", "127.0.0.1", "--name", "Test Mac"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let mut lines = tokio::io::BufReader::new(child.stderr.take().unwrap()).lines();
    let line = tokio::time::timeout(Duration::from_secs(10), lines.next_line())
        .await
        .expect("daemon started")
        .unwrap()
        .expect("startup line");
    tokio::spawn(async move { while let Ok(Some(_)) = lines.next_line().await {} });
    // "agy-pocket daemon: socket ... · wss port N · pin P · addrs A"
    let field = |name: &str| -> String {
        line.split(" · ")
            .find_map(|part| part.strip_prefix(name))
            .unwrap_or_else(|| panic!("no {name} in {line}"))
            .to_string()
    };
    DaemonProc {
        port: field("wss port ").parse().unwrap(),
        pin: field("pin "),
        child,
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_session_survives_a_daemon_restart() {
    let tmp = tempfile::tempdir().unwrap();
    let dir = tmp.path().join("state");
    let mut first = spawn_daemon(&dir).await;

    let out = tokio::process::Command::new(BIN)
        .args(["pair", "--dir"])
        .arg(&dir)
        .output()
        .await
        .unwrap();
    let text = String::from_utf8_lossy(&out.stdout);
    let uri = text
        .lines()
        .find(|l| l.starts_with("agypocket://"))
        .unwrap();
    let p = PairUri::parse(uri).unwrap();
    assert_eq!(p.fp, first.pin);
    let mut phone = Phone::connect(&p.addrs[0], &p.fp).await.unwrap();
    phone
        .send(json!({"type":"pair","v":1,"token":p.token,"device_name":"test phone"}))
        .await;
    let paired = phone.recv_type("paired").await;
    let (device_id, secret) = (
        paired["device_id"].as_str().unwrap().to_string(),
        paired["device_secret"].as_str().unwrap().to_string(),
    );

    let log = tmp.path().join("received");
    let agy = fake_agy(tmp.path());
    let mut child = wrapper(
        &agy_pocket::state::socket_path(&dir),
        &agy,
        tmp.path(),
        &[log.as_os_str()],
    );
    let started = phone.recv_type("session_started").await;
    let sid = started["session"]["id"].as_str().unwrap().to_string();
    let started_at = started["session"]["started_at"].clone();
    let card = phone.recv_type("card").await;
    let cid = card["card"]["id"].as_str().unwrap().to_string();
    // The chat: the tool row above the card.
    let tool =
        json!([{"id":1,"kind":"tool","name":"Bash","args":"echo hi","status":"done","output":[]}]);
    phone.send(subscribe_chat(&sid)).await;
    chat_until(&mut phone, &mut Vec::new(), &tool).await;

    // The menu-bar app goes away; agy keeps running in the wrapper.
    first.child.kill().await.unwrap();
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    while phone.recv(Duration::from_millis(500)).await.is_some() {
        assert!(tokio::time::Instant::now() < deadline, "link stayed up");
    }
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(child.try_wait().unwrap().is_none(), "agy is still running");

    // A new daemon on the same state directory and socket path.
    let second = spawn_daemon(&dir).await;
    assert_eq!(second.pin, p.fp, "same certificate");
    let mut phone = Phone::connect(&format!("127.0.0.1:{}", second.port), &p.fp)
        .await
        .unwrap();
    phone
        .send(json!({"type":"hello","v":1,"device_id":device_id,"secret":secret}))
        .await;
    phone.recv_type("welcome").await;
    let again = phone.recv_type("session_started").await;
    assert_eq!(again["resumed"], true);
    let session = &again["session"];
    assert_eq!(session["id"], sid.as_str(), "same session id");
    assert_eq!(session["started_at"], started_at);
    assert_eq!(session["state"], "card");
    assert_eq!(session["card"]["id"], cid.as_str(), "the open card");
    assert_eq!(session["card"]["question"], "Run this command?");
    // The wrapper kept the chat and gave it to the new daemon.
    phone.send(subscribe_chat(&sid)).await;
    chat_until(&mut phone, &mut Vec::new(), &tool).await;

    // The answer still reaches agy.
    phone.send(answer(&sid, 2, &cid)).await;
    assert_eq!(
        phone.recv_type("card_resolved").await["card_id"],
        cid.as_str()
    );
    assert_eq!(phone.recv_type("session_ended").await["exit_code"], 3);
    assert_eq!(child.wait().await.unwrap().code(), Some(3));
    assert_eq!(std::fs::read(&log).unwrap(), b"2");
}

#[test]
fn help_marks_the_test_only_daemon_flags() {
    let out = std::process::Command::new(BIN)
        .arg("--help")
        .output()
        .unwrap();
    assert!(out.status.success());
    let text = String::from_utf8_lossy(&out.stdout);
    assert!(text.contains("testing only"), "{text}");
    assert!(text.contains("--advertise IP:PORT,..."));
    assert!(text.contains("--name NAME"));

    let tmp = tempfile::tempdir().unwrap();
    let out = std::process::Command::new(BIN)
        .args(["daemon", "--dir"])
        .arg(tmp.path())
        .args(["--port", "0", "--advertise", "not-an-address"])
        .output()
        .unwrap();
    assert_eq!(out.status.code(), Some(2));
    assert!(String::from_utf8_lossy(&out.stderr).contains("not ipv4:port"));
}

fn cli(args: &[&std::ffi::OsStr]) -> std::process::Output {
    std::process::Command::new(BIN).args(args).output().unwrap()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn cli_options_work_before_or_after_arguments() {
    let tmp = tempfile::tempdir().unwrap();
    let h = start(tmp.path(), 600_000).await;
    let dir = tmp.path().join("state");
    let d = dir.as_os_str();
    let (_a, _, first, _) = pair(&h).await;
    let (_b, _, second, _) = pair(&h).await;

    // `revoke ID --dir DIR`, the order --help shows, reaches this daemon.
    let out = cli(&["revoke".as_ref(), first.as_ref(), "--dir".as_ref(), d]);
    assert!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert!(h.devices().iter().all(|x| x.device_id != first));
    // And `revoke --dir DIR ID`.
    let out = cli(&["revoke".as_ref(), "--dir".as_ref(), d, second.as_ref()]);
    assert!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert!(h.devices().is_empty());

    let out = cli(&["status".as_ref(), "--dir".as_ref(), d]);
    let v: Value = serde_json::from_slice(&out.stdout).unwrap();
    assert_eq!(v["port"], h.port());
    assert_eq!(v["devices"], json!([]));
    let out = cli(&["pair".as_ref(), "--dir".as_ref(), d]);
    let text = String::from_utf8_lossy(&out.stdout);
    let uri = text
        .lines()
        .find(|l| l.starts_with("agypocket://"))
        .unwrap();
    assert_eq!(PairUri::parse(uri).unwrap().fp, h.pin());

    // Misread options fail before any daemon is contacted.
    for (args, why) in [
        (
            vec!["revoke", "d_doesnotexist", "--dri"],
            "unknown option --dri",
        ),
        (vec!["revoke", "d_doesnotexist", "-d"], "unknown option -d"),
        (
            vec!["revoke", "d_doesnotexist", "d_other"],
            "expected 1 argument",
        ),
        (vec!["revoke"], "expected 1 argument"),
        (vec!["status", "extra"], "unexpected argument extra"),
        (vec!["status", "--dir"], "--dir needs a value"),
    ] {
        let mut full: Vec<&std::ffi::OsStr> = args.iter().map(|a| a.as_ref()).collect();
        if args.len() > 1 && args[0] == "revoke" && args[2] == "--dri" {
            full.push(d);
        }
        let out = cli(&full);
        assert_eq!(out.status.code(), Some(2), "{args:?}");
        let err = String::from_utf8_lossy(&out.stderr);
        assert!(err.contains(why), "{args:?}: {err}");
    }
}
