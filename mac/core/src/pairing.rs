//! Pairing tokens and the paired-device store.

use std::collections::HashMap;
use std::fs;
use std::io::Write;
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::ids;

pub const TOKEN_TTL_MS: u64 = 10 * 60 * 1000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TokenError {
    Unknown,
    Used,
    Expired,
}

impl TokenError {
    pub fn code(&self) -> &'static str {
        match self {
            TokenError::Unknown => "bad_token",
            TokenError::Used => "token_used",
            TokenError::Expired => "token_expired",
        }
    }

    pub fn message(&self) -> &'static str {
        match self {
            TokenError::Unknown => "unknown pairing code",
            TokenError::Used => "this pairing code was already used",
            TokenError::Expired => "this pairing code has expired",
        }
    }
}

struct TokenEntry {
    expires_at: u64,
    used: bool,
}

/// Single-use pairing tokens (256-bit) that expire after a TTL.
pub struct PairingTokens {
    ttl_ms: u64,
    tokens: HashMap<String, TokenEntry>,
}

impl PairingTokens {
    pub fn new(ttl_ms: u64) -> Self {
        PairingTokens {
            ttl_ms,
            tokens: HashMap::new(),
        }
    }

    /// A new token and its expiry time.
    pub fn issue(&mut self, now: u64) -> (String, u64) {
        self.prune(now);
        let token = ids::secret_256();
        let expires_at = now + self.ttl_ms;
        self.tokens.insert(
            token.clone(),
            TokenEntry {
                expires_at,
                used: false,
            },
        );
        (token, expires_at)
    }

    /// Use a token. A token works once, before it expires.
    pub fn consume(&mut self, token: &str, now: u64) -> Result<(), TokenError> {
        self.prune(now);
        let entry = self.tokens.get_mut(token).ok_or(TokenError::Unknown)?;
        if entry.used {
            return Err(TokenError::Used);
        }
        if now >= entry.expires_at {
            return Err(TokenError::Expired);
        }
        entry.used = true;
        Ok(())
    }

    /// Forget tokens long past expiry (kept a while so reuse and expiry still
    /// get a precise error).
    fn prune(&mut self, now: u64) {
        let ttl = self.ttl_ms;
        self.tokens
            .retain(|_, e| now < e.expires_at.saturating_add(ttl));
    }
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct Device {
    pub device_id: String,
    pub name: String,
    /// Hex SHA-256 of the device secret. The secret itself is never stored.
    pub secret_sha256: String,
    pub paired_at: u64,
    #[serde(default)]
    pub last_seen: Option<u64>,
}

#[derive(Serialize, Deserialize, Default)]
struct DeviceFile {
    devices: Vec<Device>,
}

/// `devices.json`, written atomically with mode 0600.
pub struct DeviceStore {
    path: PathBuf,
    devices: Vec<Device>,
}

impl DeviceStore {
    pub fn load(path: &Path) -> std::io::Result<Self> {
        let devices = match fs::read(path) {
            Ok(bytes) => {
                serde_json::from_slice::<DeviceFile>(&bytes)
                    .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?
                    .devices
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Vec::new(),
            Err(e) => return Err(e),
        };
        Ok(DeviceStore {
            path: path.to_path_buf(),
            devices,
        })
    }

    pub fn devices(&self) -> &[Device] {
        &self.devices
    }

    pub fn get(&self, device_id: &str) -> Option<&Device> {
        self.devices.iter().find(|d| d.device_id == device_id)
    }

    /// Create a device. Returns it and its secret (shown to the phone once).
    pub fn add(&mut self, name: &str, now: u64) -> std::io::Result<(Device, String)> {
        let secret = ids::secret_256();
        let device = Device {
            device_id: ids::prefixed_id("d_"),
            name: name.chars().take(64).collect(),
            secret_sha256: ids::sha256_hex(secret.as_bytes()),
            paired_at: now,
            last_seen: Some(now),
        };
        self.devices.push(device.clone());
        self.save()?;
        Ok((device, secret))
    }

    /// Check a device's secret (constant time over the hashes).
    pub fn verify(&self, device_id: &str, secret: &str) -> bool {
        match self.get(device_id) {
            Some(d) => ids::constant_time_eq(
                d.secret_sha256.as_bytes(),
                ids::sha256_hex(secret.as_bytes()).as_bytes(),
            ),
            None => false,
        }
    }

    pub fn touch(&mut self, device_id: &str, now: u64) {
        if let Some(d) = self.devices.iter_mut().find(|d| d.device_id == device_id) {
            d.last_seen = Some(now);
        }
    }

    pub fn remove(&mut self, device_id: &str) -> std::io::Result<bool> {
        let before = self.devices.len();
        self.devices.retain(|d| d.device_id != device_id);
        let removed = self.devices.len() != before;
        if removed {
            self.save()?;
        }
        Ok(removed)
    }

    pub fn save(&self) -> std::io::Result<()> {
        let body = serde_json::to_vec_pretty(&DeviceFile {
            devices: self.devices.clone(),
        })
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
        write_private(&self.path, &body)
    }
}

/// Write a file with mode 0600 via a temp file and rename.
pub fn write_private(path: &Path, body: &[u8]) -> std::io::Result<()> {
    let tmp = path.with_extension("tmp");
    {
        let mut f = fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .open(&tmp)?;
        f.write_all(body)?;
        f.sync_all()?;
    }
    fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600))?;
    fs::rename(&tmp, path)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn token_single_use() {
        let mut t = PairingTokens::new(1000);
        let (tok, exp) = t.issue(0);
        assert_eq!(exp, 1000);
        assert_eq!(tok.len(), 43);
        assert_eq!(t.consume(&tok, 10), Ok(()));
        assert_eq!(t.consume(&tok, 20), Err(TokenError::Used));
        assert_eq!(t.consume("nope", 20), Err(TokenError::Unknown));
    }

    #[test]
    fn token_expiry() {
        let mut t = PairingTokens::new(1000);
        let (tok, _) = t.issue(0);
        assert_eq!(t.consume(&tok, 1000), Err(TokenError::Expired));
        // Long after expiry the token is forgotten.
        assert_eq!(t.consume(&tok, 5000), Err(TokenError::Unknown));
    }

    #[test]
    fn device_store_round_trip_and_permissions() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("devices.json");
        let mut s = DeviceStore::load(&path).unwrap();
        assert!(s.devices().is_empty());
        let (d, secret) = s.add("Pixel 8", 5).unwrap();
        assert!(s.verify(&d.device_id, &secret));
        assert!(!s.verify(&d.device_id, "wrong"));
        assert!(!s.verify("d_unknown", &secret));
        let raw = fs::read_to_string(&path).unwrap();
        assert!(!raw.contains(&secret), "secret must not be stored");
        assert!(raw.contains(&ids::sha256_hex(secret.as_bytes())));
        let mode = fs::metadata(&path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
        let s2 = DeviceStore::load(&path).unwrap();
        assert_eq!(s2.devices(), s.devices());
        let mut s3 = s2;
        assert!(s3.remove(&d.device_id).unwrap());
        assert!(!s3.remove(&d.device_id).unwrap());
        assert!(DeviceStore::load(&path).unwrap().devices().is_empty());
    }
}
