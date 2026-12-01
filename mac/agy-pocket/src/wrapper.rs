//! `agy-pocket run -- <args>`: run the real agy in a PTY, mirror it to this
//! terminal byte for byte, watch its screen, and talk to the daemon.
//!
//! agy runs unmodified: same arguments, the environment agy-pocket was started
//! with (exactly, see [`crate::exec_env`]), the current directory. If the daemon is not reachable, the wrapper `exec`s
//! the real agy instead, so `agy` keeps working without agy-pocket.
//!
//! If the daemon goes away later (the menu-bar app quit or restarted), agy
//! keeps running and the wrapper reconnects with backoff, without giving up.
//! On reconnect it registers the same session id again with its start time,
//! current state, card, screen and chat.
//!
//! The chat view is built here, from the screen (see `agy_pocket_core::chat`),
//! and kept in memory for the life of the session. It is sent whole after
//! every registration, then as changes. So is the panel that holds agy's
//! keyboard, if any (`panel`, null when none is open).
//!
//! Free text from a phone may have to wait until agy closes a panel; its
//! `input_result` goes out once it was typed, or with `panel_open` when it
//! was not (see `agy_pocket_core::engine`).

use std::collections::HashMap;
use std::ffi::{OsStr, OsString};
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixStream;
use std::os::unix::process::{CommandExt, ExitStatusExt};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::mpsc::{self, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use agy_pocket_core::engine::{Engine, Out};
use agy_pocket_core::ids;
use agy_pocket_core::protocol::{Input, LocalMsg, SessionInfo, SessionState, PROTOCOL_VERSION};

use crate::daemon::now_ms;
use crate::exec_env::{self, ExecEnv};

pub struct RunOptions {
    pub socket: PathBuf,
    /// Run this instead of searching PATH (tests use a fake agy).
    pub agy: Option<PathBuf>,
    pub caffeinate: bool,
    /// Wrap agy in a PTY even without a terminal on stdin/stdout (tests,
    /// headless runs). Without it, a non-terminal run execs agy directly.
    pub headless: bool,
    /// PTY size in headless mode (default 120x40).
    pub size: Option<(u16, u16)>,
    pub args: Vec<OsString>,
}

fn is_executable(p: &Path) -> bool {
    p.metadata()
        .map(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
        .unwrap_or(false)
}

/// The first `agy` on `path_var` that is not agy-pocket itself.
pub fn resolve_agy(path_var: &OsStr, self_exe: Option<&Path>) -> Option<PathBuf> {
    let me = self_exe.and_then(|p| p.canonicalize().ok());
    for dir in std::env::split_paths(path_var) {
        let cand = dir.join("agy");
        if !is_executable(&cand) {
            continue;
        }
        if me.is_some() && cand.canonicalize().ok() == me {
            continue;
        }
        return Some(cand);
    }
    None
}

fn exec_real(real: &Path, args: &[OsString], env: Option<&Arc<ExecEnv>>) -> ! {
    let mut cmd = Command::new(real);
    cmd.arg0("agy").args(args);
    if let Some(env) = env {
        env.apply(&mut cmd);
    }
    let err = cmd.exec();
    eprintln!("agy-pocket: cannot run {}: {err}", real.display());
    std::process::exit(126);
}

fn isatty(fd: RawFd) -> bool {
    // SAFETY: isatty only inspects the descriptor.
    unsafe { libc::isatty(fd) == 1 }
}

fn winsize(fd: RawFd) -> Option<(u16, u16)> {
    // SAFETY: TIOCGWINSZ writes a winsize into ws.
    let mut ws: libc::winsize = unsafe { std::mem::zeroed() };
    let rc = unsafe { libc::ioctl(fd, libc::TIOCGWINSZ, &mut ws) };
    (rc == 0 && ws.ws_col > 0 && ws.ws_row > 0).then_some((ws.ws_col, ws.ws_row))
}

fn set_winsize(fd: RawFd, cols: u16, rows: u16) {
    let ws = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: TIOCSWINSZ reads the winsize; the kernel signals the PTY's
    // foreground process group (agy) with SIGWINCH.
    unsafe { libc::ioctl(fd, libc::TIOCSWINSZ, &ws) };
}

fn openpty(cols: u16, rows: u16) -> io::Result<(OwnedFd, OwnedFd)> {
    let mut master: libc::c_int = -1;
    let mut slave: libc::c_int = -1;
    let mut ws = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: openpty fills both descriptors on success.
    let rc = unsafe {
        libc::openpty(
            &mut master,
            &mut slave,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            &mut ws,
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: both descriptors were just opened and are owned here.
    let (master, slave) = unsafe { (OwnedFd::from_raw_fd(master), OwnedFd::from_raw_fd(slave)) };
    // agy must not inherit the master side.
    // SAFETY: fcntl on a descriptor we own.
    unsafe { libc::fcntl(master.as_raw_fd(), libc::F_SETFD, libc::FD_CLOEXEC) };
    Ok((master, slave))
}

/// Raw mode on the real terminal, restored on drop.
struct RawMode {
    fd: RawFd,
    saved: libc::termios,
}

impl RawMode {
    fn enter(fd: RawFd) -> Option<RawMode> {
        // SAFETY: tcgetattr/tcsetattr on a terminal descriptor.
        unsafe {
            let mut t: libc::termios = std::mem::zeroed();
            if libc::tcgetattr(fd, &mut t) != 0 {
                return None;
            }
            let saved = t;
            libc::cfmakeraw(&mut t);
            libc::tcsetattr(fd, libc::TCSANOW, &t);
            Some(RawMode { fd, saved })
        }
    }
}

impl Drop for RawMode {
    fn drop(&mut self) {
        // SAFETY: restores the attributes saved in `enter`.
        unsafe { libc::tcsetattr(self.fd, libc::TCSANOW, &self.saved) };
    }
}

/// First wait before reconnecting to a daemon that went away.
pub const RECONNECT_MIN: Duration = Duration::from_millis(500);
/// The wait doubles up to this, and the wrapper keeps trying.
pub const RECONNECT_MAX: Duration = Duration::from_secs(5);

enum Ev {
    Output(Vec<u8>),
    OutputClosed,
    /// Phone input from daemon connection `link`, with the daemon's `req`.
    Input {
        input: Input,
        req: Option<u64>,
        link: u64,
    },
    /// Daemon connection `link` closed.
    DaemonGone(u64),
    Resize,
    Signal(i32),
    Exit(i32),
}

/// Reconnect delays: `RECONNECT_MIN`, doubling to `RECONNECT_MAX`.
#[derive(Debug)]
pub struct Retry {
    delay: Duration,
}

impl Default for Retry {
    fn default() -> Self {
        Retry {
            delay: RECONNECT_MIN,
        }
    }
}

impl Retry {
    /// The wait before the next attempt.
    pub fn next_delay(&mut self) -> Duration {
        let d = self.delay;
        self.delay = (self.delay * 2).min(RECONNECT_MAX);
        d
    }

    pub fn reset(&mut self) {
        self.delay = RECONNECT_MIN;
    }
}

/// The daemon connection. The session is registered lazily, on the first
/// state change away from `starting`: `agy --version`, `agy -p` and other
/// runs that never draw agy's UI do not become sessions (or notifications).
/// Once registered, it is registered again after every reconnect.
struct DaemonLink {
    socket: PathBuf,
    /// Id, cwd, project and start time; state and card are filled in when a
    /// hello is sent.
    session: SessionInfo,
    stream: Option<UnixStream>,
    /// Counts connections, so a reader thread of an old one is ignored.
    generation: u64,
    registered: bool,
    /// A hello went out on some connection before (the next one resumes).
    hello_sent: bool,
    held: Vec<LocalMsg>,
    retry: Retry,
    retry_at: Option<Instant>,
    events: mpsc::Sender<Ev>,
}

impl DaemonLink {
    fn new(socket: PathBuf, session: SessionInfo, events: mpsc::Sender<Ev>) -> DaemonLink {
        DaemonLink {
            socket,
            session,
            stream: None,
            generation: 0,
            registered: false,
            hello_sent: false,
            held: Vec::new(),
            retry: Retry::default(),
            retry_at: None,
            events,
        }
    }

    /// Use `stream` as the daemon connection, with a thread reading phone
    /// input from it.
    fn attach(&mut self, stream: UnixStream) -> io::Result<()> {
        let reader = stream.try_clone()?;
        self.generation += 1;
        spawn_daemon_reader(reader, self.generation, self.events.clone());
        self.stream = Some(stream);
        self.retry_at = None;
        Ok(())
    }

    fn report(&mut self, msg: LocalMsg, engine: &Engine) {
        if self.registered {
            self.send(&msg);
            return;
        }
        match msg {
            LocalMsg::State { .. } => {
                self.registered = true;
                if self.stream.is_none() {
                    // The daemon went away before agy drew its UI: the next
                    // connection registers the session with its state then.
                    self.held.clear();
                    self.retry_at = Some(Instant::now());
                    return;
                }
                let hello = self.hello(None);
                self.send(&hello);
                for m in std::mem::take(&mut self.held) {
                    self.send(&m);
                }
                self.send(&msg);
                for m in engine.chat_snapshot() {
                    self.send(&m);
                }
                self.send(&engine.panel_msg());
            }
            // The snapshot (and the panel) after the hello carry the chat.
            m if m.chat_session().is_some() => {}
            LocalMsg::Panel { .. } => {}
            LocalMsg::Screen { .. } => {
                self.held.retain(|m| !matches!(m, LocalMsg::Screen { .. }));
                self.held.push(msg);
            }
            LocalMsg::SessionEnded { .. } => {}
            other => self.held.push(other),
        }
    }

    /// The `wrapper_hello` for the session: as it started (`engine` None, the
    /// first registration) or as it is now.
    fn hello(&mut self, engine: Option<&Engine>) -> LocalMsg {
        let mut session = self.session.clone();
        if let Some(e) = engine {
            session.state = e.state();
            session.card = e.card().cloned();
        }
        let resumed = self.hello_sent;
        self.hello_sent = true;
        LocalMsg::WrapperHello {
            v: PROTOCOL_VERSION,
            session,
            resumed,
        }
    }

    fn send(&mut self, msg: &LocalMsg) {
        let Some(s) = self.stream.as_mut() else {
            return;
        };
        let mut line = serde_json::to_string(msg).expect("serialises");
        line.push('\n');
        if s.write_all(line.as_bytes()).is_err() {
            // The daemon went away: keep running agy, and reconnect.
            self.lost(self.generation);
        }
    }

    /// Connection `generation` broke. Messages until the next connection are
    /// dropped: the hello after it carries the state that matters.
    fn lost(&mut self, generation: u64) {
        if generation != self.generation || self.stream.is_none() {
            return;
        }
        self.stream = None;
        if self.registered {
            self.retry_at = Some(Instant::now() + self.retry.next_delay());
        }
    }

    /// Reconnect when it is time to: register the session again with its
    /// current state, card and screen.
    fn tick(&mut self, engine: &Engine) {
        let Some(at) = self.retry_at else {
            return;
        };
        if self.stream.is_some() || !self.registered || Instant::now() < at {
            return;
        }
        let attached = UnixStream::connect(&self.socket).and_then(|s| self.attach(s));
        if attached.is_ok() {
            self.retry.reset();
            let hello = self.hello(Some(engine));
            self.send(&hello);
            self.send(&engine.screen_msg());
            for m in engine.chat_snapshot() {
                self.send(&m);
            }
            self.send(&engine.panel_msg());
        } else {
            self.retry_at = Some(Instant::now() + self.retry.next_delay());
        }
    }
}

/// Read phone input from the daemon until the connection closes.
fn spawn_daemon_reader(stream: UnixStream, link: u64, tx: mpsc::Sender<Ev>) {
    std::thread::spawn(move || {
        for line in BufReader::new(stream).lines() {
            let Ok(line) = line else { break };
            if let Ok(LocalMsg::Input { input, req }) = serde_json::from_str::<LocalMsg>(&line) {
                if tx.send(Ev::Input { input, req, link }).is_err() {
                    return;
                }
            }
        }
        let _ = tx.send(Ev::DaemonGone(link));
    });
}

/// Run the wrapper. Returns agy's exit code.
pub fn run(opts: RunOptions) -> i32 {
    // What the shell passed, before macOS frameworks changed `environ`.
    let env = exec_env::exec_env();
    let real = match opts.agy.clone() {
        Some(p) => p,
        None => {
            let path = env
                .as_ref()
                .and_then(|e| e.get("PATH"))
                .map(OsString::from)
                .or_else(|| std::env::var_os("PATH"))
                .unwrap_or_default();
            match resolve_agy(&path, std::env::current_exe().ok().as_deref()) {
                Some(p) => p,
                None => {
                    eprintln!("agy-pocket: no agy found in PATH");
                    return 127;
                }
            }
        }
    };
    // Pipes and scripts (`agy -p ... > out.txt`) get the real agy with the
    // real file descriptors: a PTY would change what agy writes.
    if !opts.headless && !(isatty(0) && isatty(1)) {
        exec_real(&real, &opts.args, env.as_ref());
    }
    let Ok(stream) = UnixStream::connect(&opts.socket) else {
        exec_real(&real, &opts.args, env.as_ref());
    };
    match run_wrapped(&real, opts, stream, env.as_ref()) {
        Ok(code) => code,
        Err(e) => {
            eprintln!("agy-pocket: {e}");
            1
        }
    }
}

fn run_wrapped(
    real: &Path,
    opts: RunOptions,
    stream: UnixStream,
    env: Option<&Arc<ExecEnv>>,
) -> io::Result<i32> {
    let attached = isatty(0) && isatty(1);
    let (cols, rows) = if attached {
        winsize(1).or_else(|| winsize(0)).unwrap_or((80, 24))
    } else {
        opts.size.unwrap_or((120, 40))
    };

    let cwd = std::env::current_dir().unwrap_or_else(|_| PathBuf::from("/"));
    let session = SessionInfo {
        id: ids::session_id(),
        cwd: cwd.to_string_lossy().into_owned(),
        project: cwd
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| "/".into()),
        started_at: now_ms(),
        state: SessionState::Starting,
        card: None,
    };
    let sid = session.id.clone();

    let (master, slave) = openpty(cols, rows)?;
    let mut cmd = Command::new(real);
    cmd.arg0("agy").args(&opts.args);
    cmd.stdin(Stdio::from(slave.try_clone()?))
        .stdout(Stdio::from(slave.try_clone()?))
        .stderr(Stdio::from(slave));
    // SAFETY: only async-signal-safe calls between fork and exec.
    unsafe {
        cmd.pre_exec(|| {
            if libc::setsid() == -1 {
                return Err(io::Error::last_os_error());
            }
            if libc::ioctl(0, libc::TIOCSCTTY as _, 0) == -1 {
                return Err(io::Error::last_os_error());
            }
            Ok(())
        });
    }
    // The environment the shell passed: nothing added, removed or rewritten.
    if let Some(env) = env {
        env.apply(&mut cmd);
    }
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => {
            return Err(io::Error::new(
                e.kind(),
                format!("cannot start {}: {e}", real.display()),
            ));
        }
    };
    let child_pid = child.id() as i32;

    if opts.caffeinate {
        let _ = Command::new("/usr/bin/caffeinate")
            .args(["-i", "-w", &std::process::id().to_string()])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }

    let raw = if attached { RawMode::enter(0) } else { None };
    let master_fd = master.as_raw_fd();
    let master = File::from(master);
    let writer = Arc::new(Mutex::new(master.try_clone()?));
    let (tx, rx) = mpsc::channel::<Ev>();
    let mut link = DaemonLink::new(opts.socket.clone(), session, tx.clone());
    link.attach(stream)?;

    // agy -> terminal (unchanged) and -> engine.
    {
        let mut reader = master.try_clone()?;
        let tx = tx.clone();
        std::thread::spawn(move || {
            let mut out = io::stdout();
            let mut buf = vec![0u8; 65536];
            loop {
                match reader.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        let _ = out.write_all(&buf[..n]);
                        let _ = out.flush();
                        if tx.send(Ev::Output(buf[..n].to_vec())).is_err() {
                            break;
                        }
                    }
                }
            }
            let _ = tx.send(Ev::OutputClosed);
        });
    }
    // Keyboard -> agy (unchanged). Phone input interleaves with it.
    {
        let writer = writer.clone();
        std::thread::spawn(move || {
            let mut stdin = io::stdin();
            let mut buf = [0u8; 4096];
            loop {
                match stdin.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        let mut w = writer.lock().expect("pty writer");
                        if w.write_all(&buf[..n]).is_err() {
                            break;
                        }
                    }
                }
            }
        });
    }
    // Signals: SIGWINCH resizes; SIGTERM/SIGHUP are passed on to agy.
    {
        let tx = tx.clone();
        let mut signals = signal_hook::iterator::Signals::new([
            libc::SIGWINCH,
            libc::SIGTERM,
            libc::SIGHUP,
            libc::SIGINT,
        ])?;
        std::thread::spawn(move || {
            for sig in signals.forever() {
                let ev = if sig == libc::SIGWINCH {
                    Ev::Resize
                } else {
                    Ev::Signal(sig)
                };
                if tx.send(ev).is_err() {
                    break;
                }
            }
        });
    }
    // agy's exit status.
    {
        let tx = tx.clone();
        std::thread::spawn(move || {
            let code = match child.wait() {
                Ok(s) => s.code().unwrap_or_else(|| 128 + s.signal().unwrap_or(0)),
                Err(_) => 1,
            };
            let _ = tx.send(Ev::Exit(code));
        });
    }
    drop(tx);

    let start = Instant::now();
    let now = || start.elapsed().as_millis() as u64;
    let mut engine = Engine::new(&sid, cols, rows, !attached);
    let mut exit_code: Option<i32> = None;
    let mut output_closed = false;
    let mut exit_deadline: Option<Instant> = None;
    // Free text still to be typed: its ticket, the daemon's `req` and the
    // connection that sent it.
    let mut waiting: HashMap<u64, (Option<u64>, u64)> = HashMap::new();
    let handle_out = |outs: Vec<Out>,
                      link: &mut DaemonLink,
                      engine: &Engine,
                      waiting: &mut HashMap<u64, (Option<u64>, u64)>| {
        for o in outs {
            match o {
                Out::Pty(bytes) => {
                    let _ = writer.lock().expect("pty writer").write_all(&bytes);
                }
                Out::Msg(m) => link.report(m, engine),
                Out::Settled { ticket, error } => {
                    // Only the connection that asked knows this req.
                    if let Some((Some(req), generation)) = waiting.remove(&ticket) {
                        if generation == link.generation {
                            let error = error.map(|e| e.code().to_string());
                            link.send(&LocalMsg::InputResult { req, error });
                        }
                    }
                }
            }
        }
    };
    loop {
        match rx.recv_timeout(Duration::from_millis(10)) {
            Ok(Ev::Output(bytes)) => {
                let outs = engine.on_output(&bytes, now());
                handle_out(outs, &mut link, &engine, &mut waiting)
            }
            Ok(Ev::OutputClosed) => output_closed = true,
            Ok(Ev::Input {
                input,
                req,
                link: generation,
            }) => {
                // The result now: `Some(error)`; `None` once the text is typed.
                let result = match engine.on_input(input, now()) {
                    Ok(accepted) => {
                        if let Some(ticket) = accepted.ticket {
                            waiting.insert(ticket, (req, generation));
                        }
                        let now_result = accepted.ticket.is_none();
                        handle_out(accepted.out, &mut link, &engine, &mut waiting);
                        now_result.then_some(None)
                    }
                    Err(rejected) => Some(Some(rejected.code().to_string())),
                };
                // Only the connection that asked knows this req.
                if let (Some(error), Some(req)) =
                    (result, req.filter(|_| generation == link.generation))
                {
                    link.send(&LocalMsg::InputResult { req, error });
                }
            }
            Ok(Ev::DaemonGone(generation)) => link.lost(generation),
            Ok(Ev::Resize) => {
                if let Some((c, r)) = winsize(1).or_else(|| winsize(0)) {
                    set_winsize(master_fd, c, r);
                    engine.resize(c, r);
                }
            }
            Ok(Ev::Signal(sig)) => {
                // SAFETY: signalling our own child.
                unsafe { libc::kill(child_pid, sig) };
            }
            Ok(Ev::Exit(code)) => {
                exit_code = Some(code);
                exit_deadline = Some(Instant::now() + Duration::from_millis(500));
            }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => break,
        }
        let outs = engine.on_tick(now());
        handle_out(outs, &mut link, &engine, &mut waiting);
        link.tick(&engine);
        if let Some(code) = exit_code {
            // Drain agy's last output before reporting the end.
            if output_closed || exit_deadline.is_some_and(|d| Instant::now() >= d) {
                let t = now() + 1000;
                let outs = engine.on_tick(t);
                handle_out(outs, &mut link, &engine, &mut waiting);
                link.report(
                    LocalMsg::SessionEnded {
                        session_id: sid.clone(),
                        exit_code: Some(code),
                    },
                    &engine,
                );
                break;
            }
        }
    }
    drop(raw);
    Ok(exit_code.unwrap_or(1))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn reconnect_backoff_grows_to_five_seconds_and_resets() {
        let mut r = Retry::default();
        let waits: Vec<u128> = (0..7).map(|_| r.next_delay().as_millis()).collect();
        assert_eq!(waits, [500, 1000, 2000, 4000, 5000, 5000, 5000]);
        r.reset();
        assert_eq!(r.next_delay(), RECONNECT_MIN);
    }

    #[test]
    fn resolve_skips_self_and_non_executables() {
        let tmp = tempfile::tempdir().unwrap();
        let (a, b, c) = (
            tmp.path().join("a"),
            tmp.path().join("b"),
            tmp.path().join("c"),
        );
        for d in [&a, &b, &c] {
            fs::create_dir(d).unwrap();
        }
        let me = tmp.path().join("agy-pocket");
        fs::write(&me, "#!/bin/sh\n").unwrap();
        fs::set_permissions(&me, fs::Permissions::from_mode(0o755)).unwrap();
        std::os::unix::fs::symlink(&me, a.join("agy")).unwrap();
        fs::write(b.join("agy"), "not executable").unwrap();
        fs::write(c.join("agy"), "#!/bin/sh\n").unwrap();
        fs::set_permissions(c.join("agy"), fs::Permissions::from_mode(0o755)).unwrap();
        let path = std::env::join_paths([&a, &b, &c]).unwrap();
        assert_eq!(resolve_agy(&path, Some(&me)), Some(c.join("agy")));
        assert_eq!(resolve_agy(&path, None), Some(a.join("agy")));
        let only_self = std::env::join_paths([&a]).unwrap();
        assert_eq!(resolve_agy(&only_self, Some(&me)), None);
    }
}
