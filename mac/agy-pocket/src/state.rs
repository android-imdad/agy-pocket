//! The daemon's state directory: `~/Library/Application Support/agy-pocket/`
//! (mode 0700), holding the socket, the TLS key pair, the paired devices and
//! the config.

use std::fs;
use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

use agy_pocket_core::ids;
use agy_pocket_core::pairing::write_private;
use serde::{Deserialize, Serialize};

pub const DEFAULT_PORT: u16 = 47347;

pub fn default_dir() -> PathBuf {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/"));
    home.join("Library/Application Support/agy-pocket")
}

pub fn socket_path(dir: &Path) -> PathBuf {
    dir.join("daemon.sock")
}

/// Create the directory if needed and make it 0700.
pub fn ensure_dir(dir: &Path) -> io::Result<()> {
    fs::create_dir_all(dir)?;
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700))
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct Config {
    #[serde(default = "default_port")]
    pub port: u16,
    #[serde(default = "default_bind")]
    pub bind: String,
    /// The menu's "Check for updates automatically" (the menu-bar app only).
    #[serde(default = "default_true")]
    pub check_updates: bool,
}

fn default_true() -> bool {
    true
}

fn default_port() -> u16 {
    DEFAULT_PORT
}

fn default_bind() -> String {
    "0.0.0.0".into()
}

impl Default for Config {
    fn default() -> Self {
        Config {
            port: DEFAULT_PORT,
            bind: default_bind(),
            check_updates: true,
        }
    }
}

impl Config {
    /// Read `config.json`, writing the defaults if it does not exist.
    pub fn load_or_create(dir: &Path) -> io::Result<Config> {
        let path = dir.join("config.json");
        match fs::read(&path) {
            Ok(b) => serde_json::from_slice(&b)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e)),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                let c = Config::default();
                write_private(
                    &path,
                    &serde_json::to_vec_pretty(&c).expect("config serialises"),
                )?;
                Ok(c)
            }
            Err(e) => Err(e),
        }
    }

    /// Turn the automatic update check on or off in `config.json`, keeping
    /// every other setting in the file as it is.
    pub fn set_check_updates(dir: &Path, enabled: bool) -> io::Result<()> {
        let path = dir.join("config.json");
        let mut doc = match fs::read(&path) {
            Ok(b) => serde_json::from_slice::<serde_json::Value>(&b)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?,
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                serde_json::to_value(Config::default()).expect("config serialises")
            }
            Err(e) => return Err(e),
        };
        let obj = doc.as_object_mut().ok_or_else(|| {
            io::Error::new(io::ErrorKind::InvalidData, "config.json is not an object")
        })?;
        obj.insert("check_updates".into(), enabled.into());
        write_private(
            &path,
            &serde_json::to_vec_pretty(&doc).expect("config serialises"),
        )
    }
}

#[derive(Serialize, Deserialize)]
struct Identity {
    mac_id: String,
}

/// A stable id for this Mac, made on first run.
pub fn mac_id(dir: &Path) -> io::Result<String> {
    let path = dir.join("identity.json");
    if let Ok(b) = fs::read(&path) {
        if let Ok(i) = serde_json::from_slice::<Identity>(&b) {
            return Ok(i.mac_id);
        }
    }
    let id = ids::prefixed_id("m_");
    write_private(
        &path,
        &serde_json::to_vec(&Identity { mac_id: id.clone() }).expect("serialises"),
    )?;
    Ok(id)
}

/// The Mac's display name (System Settings > General > Sharing).
pub fn mac_name() -> String {
    let out = std::process::Command::new("/usr/sbin/scutil")
        .args(["--get", "ComputerName"])
        .output();
    if let Ok(o) = out {
        let s = String::from_utf8_lossy(&o.stdout).trim().to_string();
        if o.status.success() && !s.is_empty() {
            return s;
        }
    }
    let mut buf = [0u8; 256];
    // SAFETY: buf is valid for its length; gethostname NUL-terminates on success.
    let rc = unsafe { libc::gethostname(buf.as_mut_ptr().cast(), buf.len()) };
    if rc == 0 {
        let end = buf.iter().position(|&b| b == 0).unwrap_or(buf.len());
        return String::from_utf8_lossy(&buf[..end]).into_owned();
    }
    "Mac".into()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn config_defaults_and_dir_mode() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("state");
        ensure_dir(&dir).unwrap();
        assert_eq!(
            fs::metadata(&dir).unwrap().permissions().mode() & 0o777,
            0o700
        );
        let c = Config::load_or_create(&dir).unwrap();
        assert_eq!(c, Config::default());
        fs::write(dir.join("config.json"), r#"{"port":5000}"#).unwrap();
        assert_eq!(
            Config::load_or_create(&dir).unwrap(),
            Config {
                port: 5000,
                bind: "0.0.0.0".into(),
                check_updates: true,
            }
        );
        Config::set_check_updates(&dir, false).unwrap();
        let c = Config::load_or_create(&dir).unwrap();
        assert!(!c.check_updates);
        assert_eq!(c.port, 5000, "other settings are kept");
        Config::set_check_updates(&dir, true).unwrap();
        assert!(Config::load_or_create(&dir).unwrap().check_updates);
        assert_eq!(
            fs::metadata(dir.join("config.json"))
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
        let fresh = dir.join("fresh");
        ensure_dir(&fresh).unwrap();
        Config::set_check_updates(&fresh, false).unwrap();
        assert_eq!(
            Config::load_or_create(&fresh).unwrap(),
            Config {
                check_updates: false,
                ..Config::default()
            }
        );
        let id = mac_id(&dir).unwrap();
        assert_eq!(mac_id(&dir).unwrap(), id);
        assert!(!mac_name().is_empty());
    }
}
