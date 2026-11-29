//! `agy-pocket` command line.

use std::ffi::OsString;
use std::io::{BufRead, BufReader, Write};
use std::net::SocketAddrV4;
use std::os::unix::net::UnixStream;
use std::path::PathBuf;

use agy_pocket::daemon::{self, Options};
use agy_pocket::state;
use agy_pocket::wrapper::{self, RunOptions};
use agy_pocket_core::protocol::LocalMsg;
use agy_pocket_core::shell;

const USAGE: &str = "usage:
  agy-pocket run [--socket PATH] [--agy PATH] [--no-caffeinate] [--headless [--size COLSxROWS]] -- [agy args...]
  agy-pocket app [--dir DIR]                     menu-bar app with the daemon
  agy-pocket daemon [--dir DIR] [--port N] [--bind ADDR]   daemon without the menu bar
  agy-pocket pair [--dir DIR]                    print a pairing code (QR + text)
  agy-pocket status [--dir DIR]
  agy-pocket revoke DEVICE_ID [--dir DIR]
  agy-pocket install-shell | remove-shell [--zshrc PATH]

testing only (for a second test \"Mac\" on the same machine):
  agy-pocket daemon ... [--name NAME] [--advertise IP:PORT,...]
      --name       show NAME to phones instead of the Mac's name
      --advertise  put these addresses in pairing links and welcomes
                   instead of the Mac's interface addresses";

fn usage() -> i32 {
    eprintln!("{USAGE}");
    2
}

/// `--advertise` value: comma-separated `ipv4:port`, what phones accept.
fn parse_advertise(list: &str) -> Result<Vec<String>, String> {
    let addrs: Vec<String> = list
        .split(',')
        .map(str::trim)
        .filter(|a| !a.is_empty())
        .map(|a| {
            a.parse::<SocketAddrV4>()
                .map(|s| s.to_string())
                .map_err(|_| format!("--advertise: {a} is not ipv4:port"))
        })
        .collect::<Result<_, _>>()?;
    if addrs.is_empty() {
        return Err("--advertise needs at least one ipv4:port".into());
    }
    Ok(addrs)
}

struct Flags {
    values: Vec<(String, Option<String>)>,
    rest: Vec<OsString>,
}

impl Flags {
    /// Parse `--name value` / `--switch` options until `--` or the first
    /// positional argument; everything after `--` is kept verbatim.
    fn parse(args: Vec<OsString>, switches: &[&str]) -> Result<Flags, String> {
        let mut values = Vec::new();
        let mut rest = Vec::new();
        let mut it = args.into_iter();
        while let Some(a) = it.next() {
            let s = a.to_string_lossy().into_owned();
            if s == "--" {
                rest.extend(it);
                break;
            }
            if let Some(name) = s.strip_prefix("--") {
                if switches.contains(&name) {
                    values.push((name.to_string(), None));
                } else {
                    let v = it.next().ok_or_else(|| format!("--{name} needs a value"))?;
                    values.push((name.to_string(), Some(v.to_string_lossy().into_owned())));
                }
            } else {
                rest.push(a);
                rest.extend(it);
                break;
            }
        }
        Ok(Flags { values, rest })
    }

    fn get(&self, name: &str) -> Option<&str> {
        self.values
            .iter()
            .rev()
            .find(|(n, _)| n == name)
            .and_then(|(_, v)| v.as_deref())
    }

    fn has(&self, name: &str) -> bool {
        self.values.iter().any(|(n, _)| n == name)
    }

    fn dir(&self) -> PathBuf {
        self.get("dir")
            .map(PathBuf::from)
            .unwrap_or_else(state::default_dir)
    }
}

fn control(dir: &std::path::Path, msg: &LocalMsg) -> Result<LocalMsg, String> {
    let path = state::socket_path(dir);
    let mut s = UnixStream::connect(&path)
        .map_err(|e| format!("daemon not running ({}): {e}", path.display()))?;
    let mut line = serde_json::to_string(msg).map_err(|e| e.to_string())?;
    line.push('\n');
    s.write_all(line.as_bytes()).map_err(|e| e.to_string())?;
    let mut reply = String::new();
    BufReader::new(s)
        .read_line(&mut reply)
        .map_err(|e| e.to_string())?;
    serde_json::from_str(&reply).map_err(|e| format!("bad reply: {e}"))
}

fn main() {
    let mut args: Vec<OsString> = std::env::args_os().skip(1).collect();
    if args.is_empty() {
        std::process::exit(usage());
    }
    let cmd = args.remove(0).to_string_lossy().into_owned();
    let code = match cmd.as_str() {
        "help" | "--help" | "-h" => {
            println!("{USAGE}");
            0
        }
        "run" => match Flags::parse(args, &["no-caffeinate", "headless"]) {
            Ok(f) => {
                let size = f.get("size").and_then(|s| {
                    let (c, r) = s.split_once('x')?;
                    Some((c.parse().ok()?, r.parse().ok()?))
                });
                wrapper::run(RunOptions {
                    socket: f
                        .get("socket")
                        .map(PathBuf::from)
                        .unwrap_or_else(|| state::socket_path(&state::default_dir())),
                    agy: f.get("agy").map(PathBuf::from),
                    caffeinate: !f.has("no-caffeinate"),
                    headless: f.has("headless"),
                    size,
                    args: f.rest,
                })
            }
            Err(e) => {
                eprintln!("agy-pocket: {e}");
                usage()
            }
        },
        "app" => match Flags::parse(args, &[]) {
            #[cfg(target_os = "macos")]
            Ok(f) => agy_pocket::tray::run_app(f.dir()),
            #[cfg(not(target_os = "macos"))]
            Ok(_) => {
                eprintln!("agy-pocket: the menu-bar app needs macOS; use `agy-pocket daemon`");
                1
            }
            Err(e) => {
                eprintln!("agy-pocket: {e}");
                usage()
            }
        },
        "daemon" => match Flags::parse(args, &[]) {
            Ok(f) => {
                let mut opts = Options::new(f.dir());
                opts.port = f.get("port").and_then(|p| p.parse().ok());
                opts.bind = f.get("bind").map(String::from);
                opts.mac_name = f.get("name").map(String::from);
                match f.get("advertise").map(parse_advertise) {
                    Some(Err(e)) => {
                        eprintln!("agy-pocket: {e}");
                        std::process::exit(usage());
                    }
                    Some(Ok(list)) => opts.advertise = Some(list),
                    None => {}
                }
                match tokio::runtime::Runtime::new() {
                    Ok(rt) => rt.block_on(async move {
                        match daemon::start(opts).await {
                            Ok(h) => {
                                eprintln!(
                                    "agy-pocket daemon: socket {} · wss port {} · pin {} · addrs {}",
                                    h.socket_path().display(),
                                    h.port(),
                                    h.pin(),
                                    h.advertised_addrs().join(",")
                                );
                                let _ = tokio::signal::ctrl_c().await;
                                h.shutdown();
                                0
                            }
                            Err(e) => {
                                eprintln!("agy-pocket: {e}");
                                1
                            }
                        }
                    }),
                    Err(e) => {
                        eprintln!("agy-pocket: {e}");
                        1
                    }
                }
            }
            Err(e) => {
                eprintln!("agy-pocket: {e}");
                usage()
            }
        },
        "pair" | "status" | "revoke" => match Flags::parse(args, &[]) {
            Ok(f) => {
                let msg = match cmd.as_str() {
                    "pair" => LocalMsg::Control {
                        cmd: "pair_token".into(),
                        device_id: None,
                    },
                    "status" => LocalMsg::Control {
                        cmd: "status".into(),
                        device_id: None,
                    },
                    _ => match f.rest.first() {
                        Some(id) => LocalMsg::Control {
                            cmd: "revoke".into(),
                            device_id: Some(id.to_string_lossy().into_owned()),
                        },
                        None => std::process::exit(usage()),
                    },
                };
                match control(&f.dir(), &msg) {
                    Ok(LocalMsg::PairPayload { uri, expires_at }) => {
                        if let Ok(qr) = qrcode::QrCode::new(uri.as_bytes()) {
                            let art = qr
                                .render::<qrcode::render::unicode::Dense1x2>()
                                .dark_color(qrcode::render::unicode::Dense1x2::Light)
                                .light_color(qrcode::render::unicode::Dense1x2::Dark)
                                .build();
                            println!("{art}");
                        }
                        let mins = expires_at.saturating_sub(daemon::now_ms()).div_ceil(60_000);
                        println!("{uri}\n(single use, expires in {mins} minutes)");
                        0
                    }
                    Ok(LocalMsg::Error { code, message }) => {
                        eprintln!("agy-pocket: {code}: {message}");
                        1
                    }
                    Ok(other) => {
                        println!(
                            "{}",
                            serde_json::to_string_pretty(&other).unwrap_or_default()
                        );
                        0
                    }
                    Err(e) => {
                        eprintln!("agy-pocket: {e}");
                        1
                    }
                }
            }
            Err(e) => {
                eprintln!("agy-pocket: {e}");
                usage()
            }
        },
        "install-shell" | "remove-shell" => match Flags::parse(args, &[]) {
            Ok(f) => {
                let rc = f.get("zshrc").map(PathBuf::from).unwrap_or_else(|| {
                    std::env::var_os("HOME")
                        .map(PathBuf::from)
                        .unwrap_or_default()
                        .join(".zshrc")
                });
                let result = if cmd == "install-shell" {
                    std::env::current_exe()
                        .and_then(|e| e.canonicalize())
                        .and_then(|exe| shell::install(&rc, &exe))
                } else {
                    shell::remove(&rc)
                };
                match result {
                    Ok(changed) => {
                        println!(
                            "{} {}",
                            rc.display(),
                            if changed {
                                "updated"
                            } else {
                                "already up to date"
                            }
                        );
                        0
                    }
                    Err(e) => {
                        eprintln!("agy-pocket: {e}");
                        1
                    }
                }
            }
            Err(e) => {
                eprintln!("agy-pocket: {e}");
                usage()
            }
        },
        _ => usage(),
    };
    std::process::exit(code);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn advertise_takes_ipv4_and_port_only() {
        assert_eq!(
            parse_advertise("10.255.255.1:47348, 100.101.102.103:47348").unwrap(),
            ["10.255.255.1:47348", "100.101.102.103:47348"]
        );
        for bad in [
            "",
            ",",
            "10.0.0.1",
            "mac.local:47348",
            "[::1]:47348",
            "10.0.0.1:99999",
        ] {
            assert!(parse_advertise(bad).is_err(), "{bad:?}");
        }
    }
}
