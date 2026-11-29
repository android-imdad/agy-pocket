//! The pairing URI shown as a QR code.

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PairUri {
    pub name: String,
    pub addrs: Vec<String>,
    pub fp: String,
    pub token: String,
}

fn encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

fn decode(s: &str) -> Option<String> {
    let b = s.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'%' => {
                let h = std::str::from_utf8(b.get(i + 1..i + 3)?).ok()?;
                out.push(u8::from_str_radix(h, 16).ok()?);
                i += 3;
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            c => {
                out.push(c);
                i += 1;
            }
        }
    }
    String::from_utf8(out).ok()
}

impl PairUri {
    pub fn to_uri(&self) -> String {
        format!(
            "agypocket://pair?v=1&name={}&addrs={}&fp={}&t={}",
            encode(&self.name),
            self.addrs
                .iter()
                .map(|a| encode(a))
                .collect::<Vec<_>>()
                .join(","),
            self.fp,
            self.token
        )
    }

    pub fn parse(uri: &str) -> Option<PairUri> {
        let query = uri.strip_prefix("agypocket://pair?")?;
        let mut v = None;
        let (mut name, mut addrs, mut fp, mut token) = (None, None, None, None);
        for part in query.split('&') {
            let (k, val) = part.split_once('=')?;
            match k {
                "v" => v = Some(val.to_string()),
                "name" => name = Some(decode(val)?),
                "addrs" => {
                    addrs = Some(
                        val.split(',')
                            .filter(|a| !a.is_empty())
                            .map(decode)
                            .collect::<Option<Vec<_>>>()?,
                    )
                }
                "fp" => fp = Some(val.to_string()),
                "t" => token = Some(val.to_string()),
                _ => {}
            }
        }
        if v.as_deref() != Some("1") {
            return None;
        }
        let uri = PairUri {
            name: name?,
            addrs: addrs?,
            fp: fp?,
            token: token?,
        };
        if uri.fp.len() != 43 || uri.token.len() != 43 || uri.addrs.is_empty() {
            return None;
        }
        Some(uri)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip() {
        let u = PairUri {
            name: "Studio Mac’s ✓".into(),
            addrs: vec!["192.168.1.20:47347".into(), "10.0.0.5:47347".into()],
            fp: "q3uS0n2x8P0r5s2u9DkqQ6m3W1yQxQv1kR0bZ8eYJ0A".into(),
            token: "Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg".into(),
        };
        let s = u.to_uri();
        assert!(s.starts_with("agypocket://pair?v=1&name=Studio%20Mac%E2%80%99s%20%E2%9C%93&addrs=192.168.1.20%3A47347,10.0.0.5%3A47347&fp="));
        assert_eq!(PairUri::parse(&s), Some(u));
    }

    #[test]
    fn rejects_bad_uris() {
        let ok = "agypocket://pair?v=1&name=M&addrs=1.2.3.4:1&fp=q3uS0n2x8P0r5s2u9DkqQ6m3W1yQxQv1kR0bZ8eYJ0A&t=Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg";
        assert!(PairUri::parse(ok).is_some());
        assert!(PairUri::parse(&ok.replace("v=1", "v=2")).is_none());
        assert!(PairUri::parse(&ok.replace("&fp=q3uS", "&fp=")).is_none());
        assert!(PairUri::parse(&ok.replace("agypocket://", "https://")).is_none());
        assert!(PairUri::parse(&ok.replace("addrs=1.2.3.4:1", "addrs=")).is_none());
    }
}
