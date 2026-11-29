//! The virtual terminal: `alacritty_terminal` for the screen, plus a small
//! `vte` side parser that reports bells, OSC 9 notifications and the end of
//! synchronized-output frames.
//!
//! The bell must come from a parser, not a byte scan: agy also uses 0x07 to
//! terminate OSC 8 links, OSC 9 notifications and its OSC 11 query.

use std::sync::{Arc, Mutex};
use std::time::Instant;

use alacritty_terminal::event::{Event, EventListener, WindowSize};
use alacritty_terminal::grid::Dimensions;
use alacritty_terminal::index::{Column, Line};
use alacritty_terminal::term::cell::Flags;
use alacritty_terminal::term::test::TermSize;
use alacritty_terminal::term::{Config, Term, TermMode};
use alacritty_terminal::vte::ansi::{Color, NamedColor, Processor, Rgb, StdSyncHandler};
use alacritty_terminal::vte::{Params, Parser, Perform};

use crate::keys::KeyMode;
use crate::palette;
use crate::protocol::{Cursor, Run};

#[derive(Clone, Default)]
struct Sink(Arc<Mutex<Vec<Event>>>);

impl EventListener for Sink {
    fn send_event(&self, e: Event) {
        self.0.lock().expect("sink lock").push(e);
    }
}

#[derive(Default)]
struct Hints {
    bells: u32,
    osc9: Vec<String>,
    frames_ended: u32,
}

impl Perform for Hints {
    fn execute(&mut self, byte: u8) {
        if byte == 0x07 {
            self.bells += 1;
        }
    }

    fn osc_dispatch(&mut self, params: &[&[u8]], _bell_terminated: bool) {
        // OSC 9 ; <text> is a desktop notification. OSC 9 ; 4 ; ... is progress.
        if params.len() >= 2 && params[0] == b"9" && params[1] != b"4" {
            let text: Vec<String> = params[1..]
                .iter()
                .map(|p| String::from_utf8_lossy(p).into_owned())
                .collect();
            self.osc9.push(text.join(";"));
        }
    }

    fn csi_dispatch(&mut self, params: &Params, intermediates: &[u8], _ignore: bool, c: char) {
        if c == 'l' && intermediates == b"?" && params.iter().any(|p| p.first() == Some(&2026)) {
            self.frames_ended += 1;
        }
    }
}

/// What one `feed` call saw.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct FeedResult {
    /// Bytes the emulator wants to write back (query replies). Empty when
    /// queries are left to a real terminal.
    pub replies: Vec<u8>,
    /// Standalone BEL characters.
    pub bells: u32,
    /// OSC 9 notification texts.
    pub osc9: Vec<String>,
    /// `CSI ? 2026 l` (end of a synchronized frame).
    pub frames_ended: u32,
}

pub struct Emulator {
    term: Term<Sink>,
    processor: Processor<StdSyncHandler>,
    hint_parser: Parser,
    sink: Sink,
    cols: u16,
    rows: u16,
    answer_queries: bool,
}

impl Emulator {
    /// `answer_queries`: reply to DSR/DA/DECRQM/colour/kitty queries. Only
    /// when no real terminal is attached; otherwise the real one answers.
    pub fn new(cols: u16, rows: u16, answer_queries: bool) -> Self {
        let sink = Sink::default();
        let config = Config {
            kitty_keyboard: true,
            ..Default::default()
        };
        let term = Term::new(
            config,
            &TermSize::new(cols as usize, rows as usize),
            sink.clone(),
        );
        Emulator {
            term,
            processor: Processor::new(),
            hint_parser: Parser::new(),
            sink,
            cols,
            rows,
            answer_queries,
        }
    }

    pub fn feed(&mut self, bytes: &[u8]) -> FeedResult {
        self.processor.advance(&mut self.term, bytes);
        let mut hints = Hints::default();
        self.hint_parser.advance(&mut hints, bytes);
        let mut replies = Vec::new();
        for e in std::mem::take(&mut *self.sink.0.lock().expect("sink lock")) {
            if !self.answer_queries {
                continue;
            }
            match e {
                Event::PtyWrite(s) => replies.extend_from_slice(s.as_bytes()),
                Event::ColorRequest(idx, f) => {
                    let rgb = match idx {
                        256 => Rgb {
                            r: 0xdd,
                            g: 0xdd,
                            b: 0xdd,
                        },
                        257 => Rgb {
                            r: 0x11,
                            g: 0x11,
                            b: 0x11,
                        },
                        i if i < 256 => {
                            let (r, g, b) = palette::indexed(i as u8);
                            Rgb { r, g, b }
                        }
                        _ => Rgb {
                            r: 0x80,
                            g: 0x80,
                            b: 0x80,
                        },
                    };
                    replies.extend_from_slice(f(rgb).as_bytes());
                }
                Event::TextAreaSizeRequest(f) => {
                    let ws = WindowSize {
                        num_lines: self.rows,
                        num_cols: self.cols,
                        cell_width: 8,
                        cell_height: 16,
                    };
                    replies.extend_from_slice(f(ws).as_bytes());
                }
                _ => {}
            }
        }
        FeedResult {
            replies,
            bells: hints.bells,
            osc9: hints.osc9,
            frames_ended: hints.frames_ended,
        }
    }

    /// Ends a synchronized update whose 150 ms timeout has passed (or now, if
    /// `force`), the way a real terminal would.
    pub fn flush_sync(&mut self, force: bool) {
        let due = match self.processor.sync_timeout().sync_timeout() {
            Some(t) => force || Instant::now() >= t,
            None => false,
        };
        if due {
            self.processor.stop_sync(&mut self.term);
        }
    }

    pub fn resize(&mut self, cols: u16, rows: u16) {
        self.cols = cols;
        self.rows = rows;
        self.term
            .resize(TermSize::new(cols as usize, rows as usize));
    }

    pub fn size(&self) -> (u16, u16) {
        (self.cols, self.rows)
    }

    fn mode(&self) -> TermMode {
        *self.term.mode()
    }

    pub fn alt_screen(&self) -> bool {
        self.mode().contains(TermMode::ALT_SCREEN)
    }

    pub fn bracketed_paste(&self) -> bool {
        self.mode().contains(TermMode::BRACKETED_PASTE)
    }

    pub fn key_mode(&self) -> KeyMode {
        let m = self.mode();
        let flag = |f: TermMode, bit: u8| if m.contains(f) { bit } else { 0 };
        KeyMode {
            kitty_flags: flag(TermMode::DISAMBIGUATE_ESC_CODES, 1)
                | flag(TermMode::REPORT_EVENT_TYPES, 2)
                | flag(TermMode::REPORT_ALTERNATE_KEYS, 4)
                | flag(TermMode::REPORT_ALL_KEYS_AS_ESC, 8)
                | flag(TermMode::REPORT_ASSOCIATED_TEXT, 16),
            app_cursor: m.contains(TermMode::APP_CURSOR),
        }
    }

    pub fn cursor(&self) -> Cursor {
        let p = self.term.grid().cursor.point;
        Cursor {
            row: p.line.0.max(0) as u16,
            col: p.column.0 as u16,
            visible: self.mode().contains(TermMode::SHOW_CURSOR),
        }
    }

    /// Text of every visible row, trailing spaces trimmed.
    pub fn rows_text(&self) -> Vec<String> {
        let grid = self.term.grid();
        (0..self.term.screen_lines())
            .map(|r| {
                let row = &grid[Line(r as i32)];
                let mut s = String::new();
                for c in 0..self.term.columns() {
                    let cell = &row[Column(c)];
                    if cell
                        .flags
                        .intersects(Flags::WIDE_CHAR_SPACER | Flags::LEADING_WIDE_CHAR_SPACER)
                    {
                        continue;
                    }
                    s.push(cell.c);
                    if let Some(z) = cell.zerowidth() {
                        s.extend(z.iter());
                    }
                }
                s.truncate(s.trim_end().len());
                s
            })
            .collect()
    }

    /// Styled runs for every visible row, for the phone's mirror.
    pub fn screen_lines(&self) -> Vec<Vec<Run>> {
        let grid = self.term.grid();
        let cols = self.term.columns();
        (0..self.term.screen_lines())
            .map(|r| {
                let row = &grid[Line(r as i32)];
                // Last column that shows something: a glyph or a coloured background.
                let end = (0..cols)
                    .rev()
                    .find(|&c| {
                        let cell = &row[Column(c)];
                        cell.c != ' ' || !matches!(cell.bg, Color::Named(NamedColor::Background))
                    })
                    .map(|c| c + 1)
                    .unwrap_or(0);
                let mut runs: Vec<Run> = Vec::new();
                for c in 0..end {
                    let cell = &row[Column(c)];
                    if cell
                        .flags
                        .intersects(Flags::WIDE_CHAR_SPACER | Flags::LEADING_WIDE_CHAR_SPACER)
                    {
                        continue;
                    }
                    let (fg, fg_dim) = color_hex(cell.fg);
                    let (bg, _) = color_hex(cell.bg);
                    let style = Run {
                        t: String::new(),
                        fg,
                        bg,
                        b: cell.flags.contains(Flags::BOLD),
                        d: cell.flags.contains(Flags::DIM) || fg_dim,
                        i: cell.flags.contains(Flags::ITALIC),
                        u: cell.flags.intersects(Flags::ALL_UNDERLINES),
                        inv: cell.flags.contains(Flags::INVERSE),
                    };
                    let same = runs.last().is_some_and(|l| {
                        l.fg == style.fg
                            && l.bg == style.bg
                            && l.b == style.b
                            && l.d == style.d
                            && l.i == style.i
                            && l.u == style.u
                            && l.inv == style.inv
                    });
                    if !same {
                        runs.push(style);
                    }
                    let last = runs.last_mut().expect("run pushed");
                    last.t.push(cell.c);
                    if let Some(z) = cell.zerowidth() {
                        last.t.extend(z.iter());
                    }
                }
                runs
            })
            .collect()
    }
}

/// `#rrggbb` for a cell colour, `None` for the terminal default, plus whether
/// the colour was a "dim" variant.
fn color_hex(c: Color) -> (Option<String>, bool) {
    match c {
        Color::Spec(rgb) => (Some(palette::hex((rgb.r, rgb.g, rgb.b))), false),
        Color::Indexed(i) => (Some(palette::hex(palette::indexed(i))), false),
        Color::Named(n) => {
            let idx = n as usize;
            if idx < 16 {
                return (Some(palette::hex(palette::indexed(idx as u8))), false);
            }
            let dim_base = match n {
                NamedColor::DimBlack => Some(0),
                NamedColor::DimRed => Some(1),
                NamedColor::DimGreen => Some(2),
                NamedColor::DimYellow => Some(3),
                NamedColor::DimBlue => Some(4),
                NamedColor::DimMagenta => Some(5),
                NamedColor::DimCyan => Some(6),
                NamedColor::DimWhite => Some(7),
                _ => None,
            };
            match dim_base {
                Some(i) => (Some(palette::hex(palette::indexed(i))), true),
                None => (None, n == NamedColor::DimForeground),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bell_osc_and_frames() {
        let mut e = Emulator::new(20, 4, false);
        let r = e.feed(b"hi\x07\x1b]9;Antigravity CLI is ready for input\x07\x1b]8;;\x07\x1b[?2026h\x1b[?2026l");
        assert_eq!(r.bells, 1, "OSC terminators are not bells");
        assert_eq!(
            r.osc9,
            vec!["Antigravity CLI is ready for input".to_string()]
        );
        assert_eq!(r.frames_ended, 1);
        assert!(r.replies.is_empty());
        assert_eq!(e.rows_text()[0], "hi");
    }

    #[test]
    fn osc9_progress_is_not_a_notification() {
        let mut e = Emulator::new(20, 4, false);
        assert!(e.feed(b"\x1b]9;4;1;50\x07").osc9.is_empty());
    }

    #[test]
    fn hpa_and_rep_render() {
        // agy draws with HPA (CSI n `) and REP (CSI n b); vt100 got these wrong.
        let mut e = Emulator::new(20, 2, false);
        e.feed(b"\x1b[5`h\x1b[3bX");
        assert_eq!(e.rows_text()[0], "    hhhhX");
    }

    #[test]
    fn answers_queries_only_when_asked() {
        let mut quiet = Emulator::new(20, 4, false);
        assert!(quiet.feed(b"\x1b[6n\x1b[c").replies.is_empty());
        let mut answering = Emulator::new(20, 4, true);
        let r = answering.feed(b"ab\x1b[6n");
        assert_eq!(r.replies, b"\x1b[1;3R");
    }

    #[test]
    fn tracks_kitty_flags_and_modes() {
        let mut e = Emulator::new(20, 4, false);
        assert_eq!(e.key_mode().kitty_flags, 0);
        // agy's order: alt screen first, then the push. Each screen has its
        // own keyboard-mode stack, as in the kitty spec.
        e.feed(b"\x1b[?1049h\x1b[?2004h\x1b[>5u\x1b[?1h");
        let m = e.key_mode();
        assert_eq!(m.kitty_flags, 5);
        assert!(m.app_cursor);
        assert!(e.bracketed_paste());
        assert!(e.alt_screen());
        e.feed(b"\x1b[<1u");
        assert_eq!(e.key_mode().kitty_flags, 0);
        e.feed(b"\x1b[>5u\x1b[?1049l");
        assert_eq!(
            e.key_mode().kitty_flags,
            0,
            "main screen keeps its own stack"
        );
    }

    #[test]
    fn styled_runs() {
        let mut e = Emulator::new(20, 2, false);
        e.feed(b"\x1b[94m> 1.\x1b[m ok \x1b[1;38;2;1;2;3mB\x1b[m");
        let l = &e.screen_lines()[0];
        assert_eq!(l[0].t, "> 1.");
        assert_eq!(l[0].fg.as_deref(), Some("#5c5cff"));
        assert_eq!(l[1].t, " ok ");
        assert_eq!(l[1].fg, None);
        assert_eq!(l[2].t, "B");
        assert!(l[2].b);
        assert_eq!(l[2].fg.as_deref(), Some("#010203"));
        assert!(e.screen_lines()[1].is_empty());
    }

    #[test]
    fn resize_changes_grid() {
        let mut e = Emulator::new(20, 4, false);
        e.resize(30, 6);
        assert_eq!(e.rows_text().len(), 6);
        assert_eq!(e.size(), (30, 6));
    }
}
