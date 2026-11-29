//! `agy-pocket run -- <args>`: run the real agy in a PTY, mirror it to this
//! terminal byte for byte, watch its screen, and talk to the daemon.
//!
//! agy runs unmodified: same arguments, the inherited environment untouched,
//! the current directory. If the daemon is not reachable, the wrapper `exec`s
//! the real agy instead, so `agy` keeps working without agy-pocket.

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

fn exec_real(real: &Path, args: &[OsString]) -> ! {
    let err = Command::new(real).arg0("agy").args(args).exec();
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

enum Ev {
    Output(Vec<u8>),
    OutputClosed,
    Input(Input),
    DaemonGone,
    Resize,
    Signal(i32),
    Exit(i32),
}

/// The daemon connection. The session is registered lazily, on the first
/// state change away from `starting`: `agy --version`, `agy -p` and other
/// runs that never draw agy's UI do not become sessions (or notifications).
struct DaemonLink {
    stream: Option<UnixStream>,
    hello: Option<LocalMsg>,
    held: Vec<LocalMsg>,
}

impl DaemonLink {
    fn report(&mut self, msg: LocalMsg) {
        if self.hello.is_none() {
            self.send(&msg);
            return;
        }
        match msg {
            LocalMsg::State { .. } => {
                if let Some(hello) = self.hello.take() {
                    self.send(&hello);
                }
                for m in std::mem::take(&mut self.held) {
                    self.send(&m);
                }
                self.send(&msg);
            }
            LocalMsg::Screen { .. } => {
                self.held.retain(|m| !matches!(m, LocalMsg::Screen { .. }));
                self.held.push(msg);
            }
            LocalMsg::SessionEnded { .. } => {}
            other => self.held.push(other),
        }
    }

    fn send(&mut self, msg: &LocalMsg) {
        let Some(s) = self.stream.as_mut() else {
            return;
        };
        let mut line = serde_json::to_string(msg).expect("serialises");
        line.push('\n');
        if s.write_all(line.as_bytes()).is_err() {
            // The daemon went away: keep running agy, just stop reporting.
            self.stream = None;
        }
    }
}

/// Run the wrapper. Returns agy's exit code.
pub fn run(opts: RunOptions) -> i32 {
    let real = match opts.agy.clone() {
        Some(p) => p,
        None => {
            let path = std::env::var_os("PATH").unwrap_or_default();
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
        exec_real(&real, &opts.args);
    }
    let Ok(stream) = UnixStream::connect(&opts.socket) else {
        exec_real(&real, &opts.args);
    };
    match run_wrapped(&real, opts, stream) {
        Ok(code) => code,
        Err(e) => {
            eprintln!("agy-pocket: {e}");
            1
        }
    }
}

fn run_wrapped(real: &Path, opts: RunOptions, stream: UnixStream) -> io::Result<i32> {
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
    let mut link = DaemonLink {
        stream: Some(stream.try_clone()?),
        hello: Some(LocalMsg::WrapperHello {
            v: PROTOCOL_VERSION,
            session,
        }),
        held: Vec::new(),
    };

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
    // The environment is inherited as is: nothing added, removed or rewritten.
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
    // Daemon -> phone input.
    {
        let tx = tx.clone();
        let reader = BufReader::new(stream);
        std::thread::spawn(move || {
            for line in reader.lines() {
                let Ok(line) = line else { break };
                if let Ok(LocalMsg::Input { input }) = serde_json::from_str::<LocalMsg>(&line) {
                    if tx.send(Ev::Input(input)).is_err() {
                        return;
                    }
                }
            }
            let _ = tx.send(Ev::DaemonGone);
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
    let handle_out = |outs: Vec<Out>, link: &mut DaemonLink| {
        for o in outs {
            match o {
                Out::Pty(bytes) => {
                    let _ = writer.lock().expect("pty writer").write_all(&bytes);
                }
                Out::Msg(m) => link.report(m),
            }
        }
    };
    loop {
        match rx.recv_timeout(Duration::from_millis(10)) {
            Ok(Ev::Output(bytes)) => handle_out(engine.on_output(&bytes, now()), &mut link),
            Ok(Ev::OutputClosed) => output_closed = true,
            Ok(Ev::Input(input)) => handle_out(engine.on_input(input, now()), &mut link),
            Ok(Ev::DaemonGone) => link.stream = None,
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
        handle_out(engine.on_tick(now()), &mut link);
        if let Some(code) = exit_code {
            // Drain agy's last output before reporting the end.
            if output_closed || exit_deadline.is_some_and(|d| Instant::now() >= d) {
                let t = now() + 1000;
                handle_out(engine.on_tick(t), &mut link);
                link.report(LocalMsg::SessionEnded {
                    session_id: sid.clone(),
                    exit_code: Some(code),
                });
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
