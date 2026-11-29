//! agy-capture: Phase 0 throwaway spike tool.
//!
//! Subcommands:
//!   run    --out DIR [--cols 120] [--rows 40] [--cwd DIR] -- CMD [ARGS...]
//!          Spawns CMD in a PTY of a fixed size. Logs every output byte
//!          (raw.bin + chunks.jsonl with timestamps), every input byte
//!          (input.jsonl), terminal events seen by the vt100 emulator
//!          (events.jsonl: standalone BELs, OSC strings, queries, mode
//!          changes), a live rendered screen (screen.txt) and status.json.
//!          Input comes from DIR/in.fifo (see `send`) and, when stdin is a
//!          TTY, from the keyboard in raw mode (output is mirrored to stdout).
//!   send   --dir DIR TOKEN...
//!          Writes keys to DIR/in.fifo. Tokens: <enter> <esc> <tab> <shift-tab>
//!          <up> <down> <left> <right> <bs> <space> <ctrl-c> <ctrl-d>
//!          <focus-in> <focus-out> <sleep:MS>, or literal text with \r \n \t
//!          \e \xNN escapes.
//!   wait   --dir DIR [--bell-gt N] [--contains S] [--quiet-ms MS]
//!          [--min-ms MS] [--exited] [--timeout SECS]
//!          Polls until any condition holds, then prints the screen.
//!   scrub  --src CAPDIR --dst DIR [--map FROM=TO]... [--upto OFF]
//!          Applies byte substitutions to the capture, remaps offsets, writes
//!          DIR/output.bin and DIR/timeline.jsonl.
//!   render --dir DIR [--cols 120] [--rows 40] [--at OFF:NAME]... [--at-inputs 1]
//!          Replays DIR/output.bin through vt100 and writes screen dumps
//!          (final, at each standalone BEL, settled after each BEL, and at
//!          requested offsets, and before each input) plus DIR/analysis.json.
//!   peek   --dir CAPDIR   Render a live capture's raw.bin and print it.

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use portable_pty::{native_pty_system, CommandBuilder, PtySize};
use serde_json::{json, Value};

// ---------------------------------------------------------------- utilities

fn epoch_ms() -> u128 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_millis()
}

fn esc_bytes(b: &[u8]) -> String {
    let mut s = String::new();
    for &c in b {
        match c {
            b'\\' => s.push_str("\\\\"),
            0x20..=0x7e => s.push(c as char),
            b'\r' => s.push_str("\\r"),
            b'\n' => s.push_str("\\n"),
            b'\t' => s.push_str("\\t"),
            0x1b => s.push_str("\\e"),
            _ => s.push_str(&format!("\\x{:02x}", c)),
        }
    }
    s
}

fn unesc(s: &str) -> Vec<u8> {
    let b = s.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'\\' && i + 1 < b.len() {
            match b[i + 1] {
                b'r' => { out.push(b'\r'); i += 2; }
                b'n' => { out.push(b'\n'); i += 2; }
                b't' => { out.push(b'\t'); i += 2; }
                b'e' => { out.push(0x1b); i += 2; }
                b'\\' => { out.push(b'\\'); i += 2; }
                b'x' if i + 3 < b.len() => {
                    let h = std::str::from_utf8(&b[i + 2..i + 4]).unwrap_or("00");
                    out.push(u8::from_str_radix(h, 16).unwrap_or(0));
                    i += 4;
                }
                _ => { out.push(b[i]); i += 1; }
            }
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    out
}

struct Args {
    flags: BTreeMap<String, Vec<String>>,
    rest: Vec<String>,
}

fn parse_args(a: &[String]) -> Args {
    let mut flags: BTreeMap<String, Vec<String>> = BTreeMap::new();
    let mut rest = Vec::new();
    let mut i = 0;
    while i < a.len() {
        if a[i] == "--" {
            rest.extend(a[i + 1..].iter().cloned());
            break;
        }
        if let Some(k) = a[i].strip_prefix("--") {
            let boolean = matches!(k, "exited");
            if boolean {
                flags.entry(k.to_string()).or_default().push("1".into());
                i += 1;
            } else {
                let v = a.get(i + 1).cloned().unwrap_or_default();
                flags.entry(k.to_string()).or_default().push(v);
                i += 2;
            }
        } else {
            rest.push(a[i].clone());
            i += 1;
        }
    }
    Args { flags, rest }
}

impl Args {
    fn get(&self, k: &str) -> Option<&str> {
        self.flags.get(k).and_then(|v| v.last()).map(|s| s.as_str())
    }
    fn all(&self, k: &str) -> Vec<String> {
        self.flags.get(k).cloned().unwrap_or_default()
    }
    fn num(&self, k: &str, d: u64) -> u64 {
        self.get(k).and_then(|s| s.parse().ok()).unwrap_or(d)
    }
}

// ---------------------------------------------------------------- emulator

#[derive(Default)]
struct Cb {
    events: Vec<Value>,
    responses: Vec<u8>,
    answer_queries: bool,
    csi_seen: BTreeMap<String, u64>,
}

fn csi_sig(i1: Option<u8>, i2: Option<u8>, params: &[&[u16]], c: char) -> String {
    let p: Vec<String> = params
        .iter()
        .map(|x| x.iter().map(|n| n.to_string()).collect::<Vec<_>>().join(":"))
        .collect();
    format!(
        "CSI {}{}{}{}",
        i1.map(|b| (b as char).to_string()).unwrap_or_default(),
        p.join(";"),
        i2.map(|b| (b as char).to_string()).unwrap_or_default(),
        c
    )
}

impl vt100::Callbacks for Cb {
    fn audible_bell(&mut self, _: &mut vt100::Screen) {
        self.events.push(json!({"ev": "bell"}));
    }
    fn visual_bell(&mut self, _: &mut vt100::Screen) {
        self.events.push(json!({"ev": "visual_bell"}));
    }
    fn resize(&mut self, _: &mut vt100::Screen, r: (u16, u16)) {
        self.events.push(json!({"ev": "resize_request", "rows": r.0, "cols": r.1}));
    }
    fn set_window_title(&mut self, _: &mut vt100::Screen, t: &[u8]) {
        self.events.push(json!({"ev": "title", "text": esc_bytes(t)}));
    }
    fn copy_to_clipboard(&mut self, _: &mut vt100::Screen, ty: &[u8], data: &[u8]) {
        self.events.push(json!({"ev": "osc52_copy", "ty": esc_bytes(ty), "len": data.len()}));
    }
    fn unhandled_control(&mut self, _: &mut vt100::Screen, b: u8) {
        self.events.push(json!({"ev": "control", "byte": b}));
    }
    fn unhandled_escape(&mut self, _: &mut vt100::Screen, i1: Option<u8>, i2: Option<u8>, b: u8) {
        let sig = format!(
            "ESC {}{}{}",
            i1.map(|b| (b as char).to_string()).unwrap_or_default(),
            i2.map(|b| (b as char).to_string()).unwrap_or_default(),
            b as char
        );
        let n = self.csi_seen.entry(sig.clone()).or_insert(0);
        *n += 1;
        if *n == 1 {
            self.events.push(json!({"ev": "esc_first", "sig": sig}));
        }
    }
    fn unhandled_csi(
        &mut self,
        screen: &mut vt100::Screen,
        i1: Option<u8>,
        i2: Option<u8>,
        params: &[&[u16]],
        c: char,
    ) {
        let sig = csi_sig(i1, i2, params, c);
        let first = |p: &[&[u16]]| p.first().and_then(|x| x.first()).copied().unwrap_or(0);
        // Queries the terminal is expected to answer.
        let is_query = matches!(
            (i1, i2, c),
            (None, None, 'n') | (_, None, 'c') | (Some(b'>'), None, 'q') | (Some(b'?'), None, 'u')
                | (_, Some(b'$'), 'p') | (None, None, 't')
        );
        if is_query {
            let mut resp: Vec<u8> = Vec::new();
            if self.answer_queries {
                match (i1, i2, c) {
                    (None, None, 'n') if first(params) == 6 => {
                        let (r, col) = screen.cursor_position();
                        resp = format!("\x1b[{};{}R", r + 1, col + 1).into_bytes();
                    }
                    (None, None, 'n') if first(params) == 5 => resp = b"\x1b[0n".to_vec(),
                    (None, None, 'c') if first(params) == 0 => resp = b"\x1b[?62;22c".to_vec(),
                    (Some(b'>'), None, 'c') => resp = b"\x1b[>1;10;0c".to_vec(),
                    _ => {}
                }
            }
            self.events.push(json!({"ev": "query", "sig": sig, "response": esc_bytes(&resp)}));
            self.responses.extend_from_slice(&resp);
            return;
        }
        let n = self.csi_seen.entry(sig.clone()).or_insert(0);
        *n += 1;
        if *n == 1 {
            self.events.push(json!({"ev": "csi_first", "sig": sig}));
        }
    }
    fn unhandled_osc(&mut self, _: &mut vt100::Screen, params: &[&[u8]]) {
        let ps: Vec<String> = params.iter().map(|p| esc_bytes(p)).collect();
        let mut resp: Vec<u8> = Vec::new();
        if self.answer_queries && params.len() == 2 && params[1] == b"?" {
            match params[0] {
                b"10" => resp = b"\x1b]10;rgb:dddd/dddd/dddd\x1b\\".to_vec(),
                b"11" => resp = b"\x1b]11;rgb:1111/1111/1111\x1b\\".to_vec(),
                _ => {}
            }
        }
        self.events.push(json!({"ev": "osc", "params": ps, "response": esc_bytes(&resp)}));
        self.responses.extend_from_slice(&resp);
    }
}

// The screen model: alacritty_terminal. vt100 (above) is kept only as an event
// logger because its callbacks expose every OSC/CSI it sees; its own grid does
// not implement HPA (CSI `) or REP (CSI b), both of which agy uses.
use alacritty_terminal::event::{Event as AEvent, EventListener, WindowSize};
use alacritty_terminal::grid::Dimensions;
use alacritty_terminal::index::{Column, Line};
use alacritty_terminal::term::cell::Flags;
use alacritty_terminal::term::test::TermSize;
use alacritty_terminal::term::{Config as TConfig, Term, TermMode};
use alacritty_terminal::vte::ansi::{Color as AColor, Processor, Rgb, StdSyncHandler};

#[derive(Clone, Default)]
struct Sink(Arc<Mutex<Vec<AEvent>>>);
impl EventListener for Sink {
    fn send_event(&self, e: AEvent) {
        self.0.lock().unwrap().push(e);
    }
}

struct Emu {
    term: Term<Sink>,
    proc_: Processor<StdSyncHandler>,
    sink: Sink,
    cols: usize,
    rows: usize,
}

impl Emu {
    fn new(cols: usize, rows: usize) -> Self {
        let sink = Sink::default();
        // kitty_keyboard: answer CSI ? u like Ghostty does.
        let cfg = TConfig { kitty_keyboard: true, ..Default::default() };
        let term = Term::new(cfg, &TermSize::new(cols, rows), sink.clone());
        Emu { term, proc_: Processor::new(), sink, cols, rows }
    }
    fn feed(&mut self, b: &[u8]) {
        self.proc_.advance(&mut self.term, b);
    }
    /// End a pending synchronized update (live: once its 150 ms timeout passed).
    fn flush_sync(&mut self, force: bool) {
        let due = match self.proc_.sync_timeout().sync_timeout() {
            Some(t) => force || Instant::now() >= t,
            None => false,
        };
        if due {
            self.proc_.stop_sync(&mut self.term);
        }
    }
    fn sync_pending(&self) -> usize {
        self.proc_.sync_bytes_count()
    }
    /// Drains emulator events. Returns (bytes to write back to the PTY, bells).
    fn drain(&mut self) -> (Vec<u8>, u32) {
        let evs: Vec<AEvent> = std::mem::take(&mut *self.sink.0.lock().unwrap());
        let mut out = Vec::new();
        let mut bells = 0;
        for e in evs {
            match e {
                AEvent::PtyWrite(s) => out.extend_from_slice(s.as_bytes()),
                AEvent::ColorRequest(idx, f) => {
                    let rgb = match idx {
                        // NamedColor::Foreground = 256, Background = 257 (OSC 10 / 11).
                        256 => Rgb { r: 0xdd, g: 0xdd, b: 0xdd },
                        257 => Rgb { r: 0x11, g: 0x11, b: 0x11 },
                        _ => Rgb { r: 0x80, g: 0x80, b: 0x80 },
                    };
                    out.extend_from_slice(f(rgb).as_bytes());
                }
                AEvent::TextAreaSizeRequest(f) => {
                    let ws = WindowSize { num_lines: self.rows as u16, num_cols: self.cols as u16,
                                          cell_width: 8, cell_height: 16 };
                    out.extend_from_slice(f(ws).as_bytes());
                }
                AEvent::Bell => bells += 1,
                _ => {}
            }
        }
        (out, bells)
    }
    fn cursor(&self) -> (i32, usize) {
        let p = self.term.grid().cursor.point;
        (p.line.0, p.column.0)
    }
    fn modes(&self) -> Value {
        let m = *self.term.mode();
        let kitty = (m.contains(TermMode::DISAMBIGUATE_ESC_CODES) as u8)
            | ((m.contains(TermMode::REPORT_EVENT_TYPES) as u8) << 1)
            | ((m.contains(TermMode::REPORT_ALTERNATE_KEYS) as u8) << 2)
            | ((m.contains(TermMode::REPORT_ALL_KEYS_AS_ESC) as u8) << 3)
            | ((m.contains(TermMode::REPORT_ASSOCIATED_TEXT) as u8) << 4);
        json!({
            "alt_screen": m.contains(TermMode::ALT_SCREEN),
            "show_cursor": m.contains(TermMode::SHOW_CURSOR),
            "app_cursor": m.contains(TermMode::APP_CURSOR),
            "app_keypad": m.contains(TermMode::APP_KEYPAD),
            "bracketed_paste": m.contains(TermMode::BRACKETED_PASTE),
            "focus_in_out": m.contains(TermMode::FOCUS_IN_OUT),
            "mouse_click": m.contains(TermMode::MOUSE_REPORT_CLICK),
            "mouse_drag": m.contains(TermMode::MOUSE_DRAG),
            "mouse_motion": m.contains(TermMode::MOUSE_MOTION),
            "sgr_mouse": m.contains(TermMode::SGR_MOUSE),
            "alternate_scroll": m.contains(TermMode::ALTERNATE_SCROLL),
            "kitty_flags": kitty,
        })
    }
    fn row_text(&self, r: usize) -> String {
        let grid = self.term.grid();
        let row = &grid[Line(r as i32)];
        let mut s = String::new();
        for c in 0..self.cols {
            let cell = &row[Column(c)];
            if cell.flags.intersects(Flags::WIDE_CHAR_SPACER | Flags::LEADING_WIDE_CHAR_SPACER) {
                continue;
            }
            s.push(cell.c);
            if let Some(z) = cell.zerowidth() {
                s.extend(z.iter());
            }
        }
        s.trim_end().to_string()
    }
    fn text(&self, header: &str) -> String {
        let mut out = String::new();
        out.push_str(header);
        out.push('\n');
        for r in 0..self.term.screen_lines() {
            out.push_str(&format!("{:02}|{}\n", r, self.row_text(r)));
        }
        out
    }
    /// Runs of non-default styling per row, so highlight-only selection is visible.
    fn attrs(&self) -> String {
        fn col(c: &AColor) -> String {
            match c {
                AColor::Named(n) => match format!("{:?}", n).as_str() {
                    "Foreground" | "Background" => "-".into(),
                    x => x.to_string(),
                },
                AColor::Spec(rgb) => format!("#{:02x}{:02x}{:02x}", rgb.r, rgb.g, rgb.b),
                AColor::Indexed(i) => format!("i{}", i),
            }
        }
        let grid = self.term.grid();
        let mut out = String::new();
        let mask = Flags::BOLD | Flags::DIM | Flags::ITALIC | Flags::UNDERLINE | Flags::INVERSE | Flags::STRIKEOUT;
        for r in 0..self.rows {
            let row = &grid[Line(r as i32)];
            let mut c = 0;
            while c < self.cols {
                let key = |x: usize| {
                    let cell = &row[Column(x)];
                    (col(&cell.fg), col(&cell.bg), cell.flags & mask)
                };
                let k = key(c);
                let start = c;
                let mut text = String::new();
                while c < self.cols && key(c) == k {
                    let cell = &row[Column(c)];
                    if !cell.flags.intersects(Flags::WIDE_CHAR_SPACER | Flags::LEADING_WIDE_CHAR_SPACER) {
                        text.push(cell.c);
                    }
                    c += 1;
                }
                let default = k.0 == "-" && k.1 == "-" && k.2.is_empty();
                if !default && !text.trim().is_empty() {
                    out.push_str(&format!("r{:02} c{:03}-{:03} fg={} bg={} {:?} |{}|\n", r, start, c - 1,
                                          k.0, k.1, k.2, text));
                }
            }
        }
        out
    }
}

fn write_atomic(path: &Path, data: &[u8]) {
    let tmp = path.with_extension("tmp");
    if fs::write(&tmp, data).is_ok() {
        let _ = fs::rename(&tmp, path);
    }
}

// ---------------------------------------------------------------- run

struct State {
    parser: vt100::Parser<Cb>,
    emu: Emu,
    out_off: u64,
    start: Instant,
    raw: File,
    chunks: File,
    inputs: File,
    events: File,
    bells: u64,
    last_modes: Option<Value>,
    dir: PathBuf,
    exited: Option<String>,
    last_out_epoch: u128,
    mirror: bool,
}

impl State {
    fn t(&self) -> u128 {
        self.start.elapsed().as_millis()
    }
    fn status(&self) {
        let m = self.emu.modes();
        let (r, c) = self.emu.cursor();
        let st = json!({
            "t_ms": self.t(), "out_bytes": self.out_off, "bells": self.bells,
            "last_out_epoch_ms": self.last_out_epoch as u64, "cursor": [r, c],
            "modes": m, "exited": self.exited, "sync_pending": self.emu.sync_pending(),
            "csi_counts": self.parser.callbacks().csi_seen,
        });
        write_atomic(&self.dir.join("status.json"), serde_json::to_string_pretty(&st).unwrap().as_bytes());
        let header = format!("# t_ms={} off={} bells={} alt={} cursor=({},{}) show_cursor={} kitty={} exited={:?}",
                             self.t(), self.out_off, self.bells, m["alt_screen"], r, c, m["show_cursor"],
                             m["kitty_flags"], self.exited);
        write_atomic(&self.dir.join("screen.txt"), self.emu.text(&header).as_bytes());
    }
}

fn run(a: &[String]) {
    let args = parse_args(a);
    let dir = PathBuf::from(args.get("out").expect("--out DIR"));
    let cols = args.num("cols", 120) as u16;
    let rows = args.num("rows", 40) as u16;
    if args.rest.is_empty() {
        eprintln!("run: missing -- CMD");
        std::process::exit(2);
    }
    fs::create_dir_all(dir.join("snapshots")).unwrap();
    let fifo = dir.join("in.fifo");
    let _ = fs::remove_file(&fifo);
    let cpath = std::ffi::CString::new(fifo.to_str().unwrap()).unwrap();
    unsafe { libc::mkfifo(cpath.as_ptr(), 0o600) };

    let pty = native_pty_system();
    let pair = pty
        .openpty(PtySize { rows, cols, pixel_width: 0, pixel_height: 0 })
        .expect("openpty");
    let mut cmd = CommandBuilder::new(&args.rest[0]);
    cmd.args(&args.rest[1..]);
    if let Some(cwd) = args.get("cwd") {
        cmd.cwd(cwd);
    }
    let mut child = pair.slave.spawn_command(cmd).expect("spawn");
    drop(pair.slave);
    let mut reader = pair.master.try_clone_reader().unwrap();
    let writer = Arc::new(Mutex::new(pair.master.take_writer().unwrap()));

    let interactive = unsafe { libc::isatty(0) } == 1;
    // Queries are answered by the alacritty emulator, unless a real terminal is attached.
    let cb = Cb::default();
    let open = |n: &str| OpenOptions::new().create(true).append(true).open(dir.join(n)).unwrap();
    let state = Arc::new(Mutex::new(State {
        parser: vt100::Parser::new_with_callbacks(rows, cols, 0, cb),
        emu: Emu::new(cols as usize, rows as usize),
        out_off: 0,
        start: Instant::now(),
        raw: open("raw.bin"),
        chunks: open("chunks.jsonl"),
        inputs: open("input.jsonl"),
        events: open("events.jsonl"),
        bells: 0,
        last_modes: None,
        dir: dir.clone(),
        exited: None,
        last_out_epoch: epoch_ms(),
        mirror: interactive,
    }));
    {
        let st = state.lock().unwrap();
        let meta = json!({"argv": args.rest, "cols": cols, "rows": rows, "cwd": args.get("cwd"),
                          "interactive": interactive, "queries_answered_by": if interactive { "real terminal" } else { "alacritty_terminal emulator (kitty_keyboard on)" },
                          "term": std::env::var("TERM").ok(), "term_program": std::env::var("TERM_PROGRAM").ok(),
                          "colorterm": std::env::var("COLORTERM").ok(), "start_epoch_ms": epoch_ms() as u64});
        fs::write(dir.join("meta.json"), serde_json::to_string_pretty(&meta).unwrap()).unwrap();
        st.status();
    }

    // Input from the FIFO (scripted keys).
    {
        let state = state.clone();
        let writer = writer.clone();
        std::thread::spawn(move || {
            let mut f = OpenOptions::new().read(true).write(true).open(&fifo).unwrap();
            let mut buf = [0u8; 4096];
            loop {
                let n = match f.read(&mut buf) { Ok(0) | Err(_) => continue, Ok(n) => n };
                let mut st = state.lock().unwrap();
                let line = json!({"t_ms": st.t(), "out_off": st.out_off, "src": "fifo", "bytes": esc_bytes(&buf[..n])});
                let _ = writeln!(st.inputs, "{}", line);
                drop(st);
                let mut w = writer.lock().unwrap();
                let _ = w.write_all(&buf[..n]);
                let _ = w.flush();
            }
        });
    }

    // Keyboard passthrough when run from a real terminal.
    let saved_termios = if interactive {
        unsafe {
            let mut t: libc::termios = std::mem::zeroed();
            libc::tcgetattr(0, &mut t);
            let saved = t;
            libc::cfmakeraw(&mut t);
            libc::tcsetattr(0, libc::TCSANOW, &t);
            Some(saved)
        }
    } else {
        None
    };
    if interactive {
        let state = state.clone();
        let writer = writer.clone();
        std::thread::spawn(move || {
            let mut stdin = std::io::stdin();
            let mut buf = [0u8; 4096];
            loop {
                let n = match stdin.read(&mut buf) { Ok(0) | Err(_) => break, Ok(n) => n };
                let mut st = state.lock().unwrap();
                let line = json!({"t_ms": st.t(), "out_off": st.out_off, "src": "tty", "bytes": esc_bytes(&buf[..n])});
                let _ = writeln!(st.inputs, "{}", line);
                drop(st);
                let mut w = writer.lock().unwrap();
                let _ = w.write_all(&buf[..n]);
                let _ = w.flush();
            }
        });
    }

    // Child waiter.
    {
        let state = state.clone();
        std::thread::spawn(move || {
            let status = child.wait();
            let mut st = state.lock().unwrap();
            st.exited = Some(format!("{:?}", status));
            st.status();
        });
    }

    // Output loop.
    let mut buf = vec![0u8; 65536];
    loop {
        let n = match reader.read(&mut buf) { Ok(0) | Err(_) => break, Ok(n) => n };
        let chunk = &buf[..n];
        let mut st = state.lock().unwrap();
        let t = st.t();
        let base = st.out_off;
        let _ = st.raw.write_all(chunk);
        let line = json!({"t_ms": t, "off": base, "len": n});
        let _ = writeln!(st.chunks, "{}", line);
        if st.mirror {
            let mut so = std::io::stdout();
            let _ = so.write_all(chunk);
            let _ = so.flush();
        }
        for (i, b) in chunk.iter().enumerate() {
            let one = std::slice::from_ref(b);
            st.parser.process(one);
            st.emu.feed(one);
            let off = base + i as u64;
            let evs: Vec<Value> = std::mem::take(&mut st.parser.callbacks_mut().events);
            let (resp, _bells) = st.emu.drain();
            for mut e in evs {
                e["t_ms"] = json!(t);
                e["off"] = json!(off);
                if e["ev"] == "bell" {
                    st.bells += 1;
                    e["n"] = json!(st.bells);
                    let hdr = format!("# bell #{} at off={} t_ms={}", st.bells, off, t);
                    let name = format!("bell-{:03}-off{}.txt", st.bells, off);
                    let _ = fs::write(st.dir.join("snapshots").join(name), st.emu.text(&hdr));
                }
                let _ = writeln!(st.events, "{}", e);
            }
            let m = st.emu.modes();
            if st.last_modes.as_ref() != Some(&m) {
                let e = json!({"t_ms": t, "off": off, "ev": "modes", "modes": m});
                let _ = writeln!(st.events, "{}", e);
                st.last_modes = Some(m);
            }
            if !resp.is_empty() && !st.mirror {
                let e = json!({"t_ms": t, "off": off, "ev": "response", "bytes": esc_bytes(&resp)});
                let _ = writeln!(st.events, "{}", e);
                let mut w = writer.lock().unwrap();
                let _ = w.write_all(&resp);
                let _ = w.flush();
            }
        }
        st.emu.flush_sync(false);
        st.out_off += n as u64;
        st.last_out_epoch = epoch_ms();
        st.status();
    }
    if let Some(t) = saved_termios {
        unsafe { libc::tcsetattr(0, libc::TCSANOW, &t) };
    }
    // Give the waiter a moment to record the exit status.
    for _ in 0..50 {
        if state.lock().unwrap().exited.is_some() {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let st = state.lock().unwrap();
    st.status();
    eprintln!("capture finished: {} bytes, {} bells, exit {:?}", st.out_off, st.bells, st.exited);
}

// ---------------------------------------------------------------- send / wait

fn read_status(dir: &Path) -> Value {
    fs::read_to_string(dir.join("status.json"))
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or(Value::Null)
}

/// Key encodings. With kitty "disambiguate" (flag 1) on, Esc and Ctrl+letter use
/// CSI u forms; Enter, Tab, Backspace, arrows and text stay legacy.
/// `<esc-legacy>` / `<ctrl-c-legacy>` force the legacy byte.
fn key_bytes(tok: &str, app_cursor: bool, kitty: bool) -> Option<Vec<u8>> {
    let arrow = |c: u8| {
        if app_cursor { vec![0x1b, b'O', c] } else { vec![0x1b, b'[', c] }
    };
    Some(match tok {
        "<enter>" => b"\r".to_vec(),
        "<esc>" if kitty => b"\x1b[27u".to_vec(),
        "<esc>" | "<esc-legacy>" => b"\x1b".to_vec(),
        "<tab>" => b"\t".to_vec(),
        "<shift-tab>" => b"\x1b[Z".to_vec(),
        "<up>" => arrow(b'A'),
        "<down>" => arrow(b'B'),
        "<right>" => arrow(b'C'),
        "<left>" => arrow(b'D'),
        "<bs>" => b"\x7f".to_vec(),
        "<space>" => b" ".to_vec(),
        "<ctrl-c>" if kitty => b"\x1b[99;5u".to_vec(),
        "<ctrl-c>" | "<ctrl-c-legacy>" => b"\x03".to_vec(),
        "<ctrl-d>" => b"\x04".to_vec(),
        "<focus-in>" => b"\x1b[I".to_vec(),
        "<focus-out>" => b"\x1b[O".to_vec(),
        _ => return None,
    })
}

fn send(a: &[String]) {
    let args = parse_args(a);
    let dir = PathBuf::from(args.get("dir").expect("--dir DIR"));
    let st = read_status(&dir);
    let app_cursor = st["modes"]["app_cursor"].as_bool().unwrap_or(false);
    let kitty = st["modes"]["kitty_flags"].as_u64().unwrap_or(0) & 1 == 1;
    let mut f = OpenOptions::new().write(true).open(dir.join("in.fifo")).expect("open fifo");
    for tok in &args.rest {
        if let Some(ms) = tok.strip_prefix("<sleep:").and_then(|x| x.strip_suffix('>')) {
            std::thread::sleep(Duration::from_millis(ms.parse().unwrap_or(0)));
            continue;
        }
        let bytes = key_bytes(tok, app_cursor, kitty).unwrap_or_else(|| unesc(tok));
        f.write_all(&bytes).unwrap();
        f.flush().unwrap();
        // Separate writes so the PTY sees distinct key events.
        std::thread::sleep(Duration::from_millis(30));
    }
}

fn wait(a: &[String]) {
    let args = parse_args(a);
    let dir = PathBuf::from(args.get("dir").expect("--dir DIR"));
    let timeout = Duration::from_secs(args.num("timeout", 120));
    let min = Duration::from_millis(args.num("min-ms", 0));
    let start = Instant::now();
    let bell_gt = args.get("bell-gt").and_then(|s| s.parse::<u64>().ok());
    let contains = args.all("contains");
    let quiet = args.get("quiet-ms").and_then(|s| s.parse::<u128>().ok());
    let want_exit = args.get("exited").is_some();
    let reason = loop {
        let el = start.elapsed();
        if el >= timeout {
            break "timeout".to_string();
        }
        if el >= min {
            let st = read_status(&dir);
            let screen = fs::read_to_string(dir.join("screen.txt")).unwrap_or_default();
            if let Some(n) = bell_gt {
                if st["bells"].as_u64().unwrap_or(0) > n {
                    break format!("bells={}", st["bells"]);
                }
            }
            if let Some(c) = contains.iter().find(|c| screen.contains(c.as_str())) {
                break format!("contains {:?}", c);
            }
            if let Some(q) = quiet {
                let last = st["last_out_epoch_ms"].as_u64().unwrap_or(0) as u128;
                if epoch_ms().saturating_sub(last) >= q {
                    break format!("quiet {}ms", q);
                }
            }
            if want_exit && !st["exited"].is_null() {
                break "exited".into();
            }
        }
        std::thread::sleep(Duration::from_millis(100));
    };
    let st = read_status(&dir);
    println!("wait: {} after {}ms; bells={} out_bytes={}", reason, start.elapsed().as_millis(), st["bells"], st["out_bytes"]);
    print!("{}", fs::read_to_string(dir.join("screen.txt")).unwrap_or_default());
    if reason == "timeout" {
        std::process::exit(1);
    }
}

// ---------------------------------------------------------------- scrub

fn read_jsonl(p: &Path) -> Vec<Value> {
    fs::read_to_string(p)
        .unwrap_or_default()
        .lines()
        .filter_map(|l| serde_json::from_str(l).ok())
        .collect()
}

fn scrub(a: &[String]) {
    let args = parse_args(a);
    let src = PathBuf::from(args.get("src").expect("--src"));
    let dst = PathBuf::from(args.get("dst").expect("--dst"));
    fs::create_dir_all(&dst).unwrap();
    let mut maps: Vec<(Vec<u8>, Vec<u8>)> = args
        .all("map")
        .iter()
        .map(|m| {
            let (f, t) = m.split_once('=').expect("FROM=TO");
            (f.as_bytes().to_vec(), t.as_bytes().to_vec())
        })
        .collect();
    maps.sort_by(|x, y| y.0.len().cmp(&x.0.len()));
    let mut raw = fs::read(src.join("raw.bin")).unwrap();
    if let Some(up) = args.get("upto").and_then(|s| s.parse::<usize>().ok()) {
        raw.truncate(up.min(raw.len()));
    }
    let old_len = raw.len() as u64;
    // Build output and an old->new offset map (cumulative deltas at replacement points).
    let mut out = Vec::with_capacity(raw.len());
    let mut deltas: Vec<(u64, i64)> = Vec::new(); // (old offset after replacement, cumulative delta)
    let mut cum: i64 = 0;
    let mut i = 0;
    let mut counts: BTreeMap<String, u64> = BTreeMap::new();
    'outer: while i < raw.len() {
        for (f, t) in &maps {
            if raw[i..].starts_with(f) {
                out.extend_from_slice(t);
                cum += t.len() as i64 - f.len() as i64;
                i += f.len();
                deltas.push((i as u64, cum));
                *counts.entry(String::from_utf8_lossy(f).to_string()).or_default() += 1;
                continue 'outer;
            }
        }
        out.push(raw[i]);
        i += 1;
    }
    let map_off = |o: u64| -> u64 {
        let idx = deltas.partition_point(|(p, _)| *p <= o);
        let d = if idx == 0 { 0 } else { deltas[idx - 1].1 };
        (o as i64 + d).max(0) as u64
    };
    let scrub_str = |s: &str| -> String {
        let mut s = s.to_string();
        for (f, t) in &maps {
            s = s.replace(&*String::from_utf8_lossy(f), &String::from_utf8_lossy(t));
        }
        s
    };
    fs::write(dst.join("output.bin"), &out).unwrap();
    let mut tl: Vec<Value> = Vec::new();
    for mut c in read_jsonl(&src.join("chunks.jsonl")) {
        let off = c["off"].as_u64().unwrap();
        if off >= old_len { continue; }
        let end = (off + c["len"].as_u64().unwrap()).min(old_len);
        let (no, ne) = (map_off(off), map_off(end));
        c = json!({"t_ms": c["t_ms"], "kind": "out", "off": no, "len": ne - no});
        tl.push(c);
    }
    for c in read_jsonl(&src.join("input.jsonl")) {
        let off = c["out_off"].as_u64().unwrap();
        if off > old_len { continue; }
        tl.push(json!({"t_ms": c["t_ms"], "kind": "in", "off": map_off(off), "src": c["src"],
                       "bytes": scrub_str(c["bytes"].as_str().unwrap_or(""))}));
    }
    // Inputs carry the output offset at the moment they were sent, so order by
    // offset first and put an input before the output chunk that starts there.
    tl.sort_by(|x, y| {
        let k = |v: &Value| (v["off"].as_u64().unwrap(), if v["kind"] == "in" { 0 } else { 1 }, v["t_ms"].as_u64().unwrap());
        k(x).cmp(&k(y))
    });
    let mut f = File::create(dst.join("timeline.jsonl")).unwrap();
    for v in &tl {
        writeln!(f, "{}", v).unwrap();
    }
    if let Ok(m) = fs::read_to_string(src.join("meta.json")) {
        fs::write(dst.join("capture-meta.json"), scrub_str(&m)).unwrap();
    }
    println!("scrub: {} -> {} bytes; replacements {:?}", old_len, out.len(), counts);
}

// ---------------------------------------------------------------- render

fn render(a: &[String]) {
    let args = parse_args(a);
    let dir = PathBuf::from(args.get("dir").expect("--dir"));
    let cols = args.num("cols", 120) as u16;
    let rows = args.num("rows", 40) as u16;
    let settle_ms = args.num("settle-ms", 1500) as u128;
    let data = fs::read(dir.join("output.bin")).unwrap();
    let tl = read_jsonl(&dir.join("timeline.jsonl"));
    let outs: Vec<(u64, u64, u128)> = tl
        .iter()
        .filter(|v| v["kind"] == "out")
        .map(|v| (v["off"].as_u64().unwrap(), v["len"].as_u64().unwrap(), v["t_ms"].as_u64().unwrap() as u128))
        .collect();
    let ins: Vec<(u64, u128)> = tl
        .iter()
        .filter(|v| v["kind"] == "in")
        .map(|v| (v["off"].as_u64().unwrap(), v["t_ms"].as_u64().unwrap() as u128))
        .collect();
    let t_of = |off: u64| -> u128 {
        outs.iter().rev().find(|(o, _, _)| *o <= off).map(|x| x.2).unwrap_or(0)
    };
    let screens = dir.join("screens");
    fs::create_dir_all(&screens).unwrap();

    // Pass 1: find events with offsets.
    let mut p = vt100::Parser::new_with_callbacks(rows, cols, 0, Cb::default());
    let mut emu = Emu::new(cols as usize, rows as usize);
    let mut events: Vec<Value> = Vec::new();
    let mut last_modes: Option<Value> = None;
    let mut dec_modes: BTreeMap<String, u64> = BTreeMap::new();
    for (i, b) in data.iter().enumerate() {
        p.process(std::slice::from_ref(b));
        emu.feed(std::slice::from_ref(b));
        let _ = emu.drain();
        for mut e in std::mem::take(&mut p.callbacks_mut().events) {
            e["off"] = json!(i);
            e["t_ms"] = json!(t_of(i as u64) as u64);
            events.push(e);
        }
        let m = emu.modes();
        if last_modes.as_ref() != Some(&m) {
            events.push(json!({"off": i, "t_ms": t_of(i as u64) as u64, "ev": "modes", "modes": m}));
            last_modes = Some(m);
        }
    }
    // Raw scan of DEC private mode sets/resets (CSI ? Pm h/l), including ones vt100 handles.
    let mut i = 0;
    while i + 3 < data.len() {
        if data[i] == 0x1b && data[i + 1] == b'[' && data[i + 2] == b'?' {
            let mut j = i + 3;
            while j < data.len() && (data[j].is_ascii_digit() || data[j] == b';') { j += 1; }
            if j < data.len() && (data[j] == b'h' || data[j] == b'l') {
                let sig = format!("?{}{}", String::from_utf8_lossy(&data[i + 3..j]), data[j] as char);
                *dec_modes.entry(sig).or_default() += 1;
            }
            i = j;
        } else {
            i += 1;
        }
    }
    let total_bel = data.iter().filter(|&&b| b == 0x07).count();
    let bells: Vec<u64> = events.iter().filter(|e| e["ev"] == "bell").map(|e| e["off"].as_u64().unwrap()).collect();

    // Targets: (offset inclusive, name).
    let mut targets: Vec<(u64, String)> = Vec::new();
    for (n, &b) in bells.iter().enumerate() {
        targets.push((b, format!("bell-{:02}-at", n + 1)));
        let tb = t_of(b);
        let next_in = ins.iter().find(|(o, t)| *o > b || (*o == b && *t > tb)).map(|x| x.0).unwrap_or(u64::MAX);
        let settled = outs
            .iter()
            .filter(|(o, l, t)| *t <= tb + settle_ms && o + l <= next_in && o + l > b)
            .map(|(o, l, _)| o + l - 1)
            .max()
            .unwrap_or(b);
        targets.push((settled, format!("bell-{:02}-settled", n + 1)));
    }
    // --at-inputs 1: the screen the user saw right before each input was sent.
    if args.get("at-inputs").is_some() {
        for (n, (o, _)) in ins.iter().enumerate() {
            if *o > 0 {
                targets.push((o - 1, format!("before-input-{:02}", n + 1)));
            }
        }
    }
    for at in args.all("at") {
        let (o, name) = at.split_once(':').expect("OFF:NAME");
        targets.push((o.parse().unwrap(), name.to_string()));
    }
    targets.push((data.len().saturating_sub(1) as u64, "final".into()));
    targets.sort();

    // Pass 2: snapshot at targets.
    let mut emu = Emu::new(cols as usize, rows as usize);
    let mut ti = 0;
    let mut written = Vec::new();
    for (i, b) in data.iter().enumerate() {
        emu.feed(std::slice::from_ref(b));
        let _ = emu.drain();
        while ti < targets.len() && targets[ti].0 == i as u64 {
            let (o, name) = &targets[ti];
            if name == "final" {
                emu.flush_sync(true);
            }
            let m = emu.modes();
            let hdr = format!("# {} off={} t_ms={} alt={} cursor={:?} show_cursor={} kitty={} sync_pending={}",
                              name, o, t_of(*o), m["alt_screen"], emu.cursor(), m["show_cursor"],
                              m["kitty_flags"], emu.sync_pending());
            fs::write(screens.join(format!("{}.txt", name)), emu.text(&hdr)).unwrap();
            fs::write(screens.join(format!("{}.attrs.txt", name)), emu.attrs()).unwrap();
            written.push(json!({"name": name, "off": o, "t_ms": t_of(*o) as u64}));
            ti += 1;
        }
    }
    let oscs: Vec<&Value> = events.iter().filter(|e| e["ev"] == "osc" || e["ev"] == "title").collect();
    let queries: Vec<&Value> = events.iter().filter(|e| e["ev"] == "query").collect();
    let modes_ev: Vec<&Value> = events.iter().filter(|e| e["ev"] == "modes").collect();
    let analysis = json!({
        "bytes": data.len(), "standalone_bells": bells, "total_0x07_bytes": total_bel,
        "osc_terminator_or_other_0x07": total_bel - bells.len(),
        "bell_events": events.iter().filter(|e| e["ev"] == "bell").collect::<Vec<_>>(),
        "osc_and_titles": oscs, "queries": queries, "mode_changes": modes_ev,
        "dec_private_modes_raw": dec_modes,
        "inputs": tl.iter().filter(|v| v["kind"] == "in").collect::<Vec<_>>(),
        "screens": written,
    });
    let mut analysis = analysis;
    analysis["unhandled_seqs_first_seen"] = json!(events
        .iter()
        .filter(|e| e["ev"] == "csi_first" || e["ev"] == "esc_first")
        .map(|e| e["sig"].clone())
        .collect::<Vec<_>>());
    fs::write(dir.join("analysis.json"), serde_json::to_string_pretty(&analysis).unwrap()).unwrap();
    println!("render: {} bytes, {} standalone BEL, {} total 0x07, {} screens", data.len(), bells.len(), total_bel, written.len());
}

/// Renders a live capture's raw.bin with the alacritty model (for captures
/// started with an older build whose live screen.txt came from vt100).
fn peek(a: &[String]) {
    let args = parse_args(a);
    let dir = PathBuf::from(args.get("dir").expect("--dir"));
    let mut emu = Emu::new(args.num("cols", 120) as usize, args.num("rows", 40) as usize);
    let data = fs::read(dir.join("raw.bin")).unwrap();
    emu.feed(&data);
    emu.flush_sync(true);
    let m = emu.modes();
    print!("{}", emu.text(&format!("# peek off={} modes={}", data.len(), m)));
}

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let rest = if a.len() > 2 { &a[2..] } else { &[][..] };
    match a.get(1).map(|s| s.as_str()) {
        Some("run") => run(rest),
        Some("send") => send(rest),
        Some("wait") => wait(rest),
        Some("scrub") => scrub(rest),
        Some("render") => render(rest),
        Some("peek") => peek(rest),
        _ => {
            eprintln!("usage: agy-capture run|send|wait|scrub|render ... (see src/main.rs header)");
            std::process::exit(2);
        }
    }
}
