//! Key encoding for phone input, following agy's current keyboard mode.

use crate::protocol::Key;

/// The parts of the terminal mode that change how keys are encoded.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct KeyMode {
    /// Kitty keyboard protocol flags agy pushed (`CSI > flags u`).
    pub kitty_flags: u8,
    /// DECCKM application cursor keys.
    pub app_cursor: bool,
}

impl KeyMode {
    fn disambiguate(&self) -> bool {
        self.kitty_flags & 1 == 1
    }
}

/// Bytes to write to the PTY for `key`.
///
/// With kitty flag 1 (disambiguate) on, Esc and Ctrl+C use their `CSI u`
/// forms. Enter, Tab, Shift+Tab, Backspace, the arrows and Page Up/Down keep
/// their legacy encodings, which the kitty protocol leaves unchanged under
/// that flag.
pub fn encode(key: Key, mode: KeyMode) -> Vec<u8> {
    let arrow = |c: u8| {
        if mode.app_cursor {
            vec![0x1b, b'O', c]
        } else {
            vec![0x1b, b'[', c]
        }
    };
    match key {
        Key::Enter => b"\r".to_vec(),
        Key::Esc if mode.disambiguate() => b"\x1b[27u".to_vec(),
        Key::Esc => b"\x1b".to_vec(),
        Key::Up => arrow(b'A'),
        Key::Down => arrow(b'B'),
        Key::Right => arrow(b'C'),
        Key::Left => arrow(b'D'),
        Key::Tab => b"\t".to_vec(),
        Key::ShiftTab => b"\x1b[Z".to_vec(),
        Key::Backspace => b"\x7f".to_vec(),
        Key::CtrlC if mode.disambiguate() => b"\x1b[99;5u".to_vec(),
        Key::CtrlC => b"\x03".to_vec(),
        Key::PageUp => b"\x1b[5~".to_vec(),
        Key::PageDown => b"\x1b[6~".to_vec(),
    }
}

/// Bytes for a panel's action key (see [`crate::panel::parse_actions`]):
/// a letter as itself, `shift+` and a letter as the capital letter, `enter`
/// as Enter. `None` for anything else. Under kitty flags 1 and 4, which agy
/// pushes (5), a printable key with no modifier other than Shift still sends
/// its text; only flag 8 (every key as an escape code) would change that, and
/// agy does not set it. agy took a plain `n` in the review this way.
pub fn encode_panel_key(id: &str, mode: KeyMode) -> Option<Vec<u8>> {
    let letter = |k: &str| {
        (k.len() == 1 && k.bytes().all(|b| b.is_ascii_lowercase())).then(|| k.as_bytes()[0])
    };
    if id == "enter" {
        return Some(encode(Key::Enter, mode));
    }
    if let Some(b) = letter(id) {
        return Some(vec![b]);
    }
    let b = letter(id.strip_prefix("shift+")?)?;
    Some(vec![b.to_ascii_uppercase()])
}

/// Text as typed into agy. Text with a newline is sent as a bracketed paste
/// when agy has bracketed paste on, so the newline does not submit early.
pub fn encode_text(text: &str, bracketed_paste: bool) -> Vec<u8> {
    if bracketed_paste && text.contains('\n') {
        let mut v = b"\x1b[200~".to_vec();
        v.extend_from_slice(text.as_bytes());
        v.extend_from_slice(b"\x1b[201~");
        v
    } else {
        text.as_bytes().to_vec()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_encodings() {
        let m = KeyMode::default();
        assert_eq!(encode(Key::Enter, m), b"\r");
        assert_eq!(encode(Key::Esc, m), b"\x1b");
        assert_eq!(encode(Key::CtrlC, m), b"\x03");
        assert_eq!(encode(Key::Up, m), b"\x1b[A");
        assert_eq!(encode(Key::Down, m), b"\x1b[B");
        assert_eq!(encode(Key::Right, m), b"\x1b[C");
        assert_eq!(encode(Key::Left, m), b"\x1b[D");
        assert_eq!(encode(Key::Tab, m), b"\t");
        assert_eq!(encode(Key::ShiftTab, m), b"\x1b[Z");
        assert_eq!(encode(Key::Backspace, m), b"\x7f");
        assert_eq!(encode(Key::PageUp, m), b"\x1b[5~");
        assert_eq!(encode(Key::PageDown, m), b"\x1b[6~");
    }

    #[test]
    fn kitty_disambiguate_changes_esc_and_ctrl_c_only() {
        let m = KeyMode {
            kitty_flags: 5,
            app_cursor: false,
        };
        assert_eq!(encode(Key::Esc, m), b"\x1b[27u");
        assert_eq!(encode(Key::CtrlC, m), b"\x1b[99;5u");
        assert_eq!(encode(Key::Enter, m), b"\r");
        assert_eq!(encode(Key::ShiftTab, m), b"\x1b[Z");
        assert_eq!(encode(Key::Down, m), b"\x1b[B");
        assert_eq!(encode(Key::PageDown, m), b"\x1b[6~");
        // Flag 4 alone (report alternate keys) does not switch Esc.
        assert_eq!(
            encode(
                Key::Esc,
                KeyMode {
                    kitty_flags: 4,
                    app_cursor: false
                }
            ),
            b"\x1b"
        );
    }

    #[test]
    fn application_cursor_arrows() {
        let m = KeyMode {
            kitty_flags: 0,
            app_cursor: true,
        };
        assert_eq!(encode(Key::Up, m), b"\x1bOA");
        assert_eq!(encode(Key::Left, m), b"\x1bOD");
    }

    #[test]
    fn panel_keys_are_their_letters() {
        for mode in [
            KeyMode::default(),
            KeyMode {
                kitty_flags: 5,
                app_cursor: true,
            },
        ] {
            assert_eq!(encode_panel_key("y", mode).unwrap(), b"y");
            assert_eq!(encode_panel_key("n", mode).unwrap(), b"n");
            assert_eq!(encode_panel_key("p", mode).unwrap(), b"p");
            assert_eq!(encode_panel_key("shift+a", mode).unwrap(), b"A");
            assert_eq!(encode_panel_key("enter", mode).unwrap(), b"\r");
        }
        for id in [
            "", "ctrl+g", "esc", "tab", "Y", "yy", "shift+", "shift+1", "1", "é",
        ] {
            assert_eq!(encode_panel_key(id, KeyMode::default()), None, "{id}");
        }
    }

    #[test]
    fn text_encoding() {
        assert_eq!(encode_text("Teal", true), b"Teal");
        assert_eq!(encode_text("a\nb", false), b"a\nb");
        assert_eq!(encode_text("a\nb", true), b"\x1b[200~a\nb\x1b[201~");
    }
}
