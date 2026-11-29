//! Random identifiers and secrets, and the hashes stored for them.

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use sha2::{Digest, Sha256};

/// `n` bytes from the OS random source.
pub fn random_bytes(n: usize) -> Vec<u8> {
    let mut v = vec![0u8; n];
    getrandom::fill(&mut v).expect("OS random source");
    v
}

pub fn b64url(bytes: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(bytes)
}

/// A 256-bit random value, base64url without padding (43 characters).
pub fn secret_256() -> String {
    b64url(&random_bytes(32))
}

/// 32 lowercase hex characters (128 bits).
pub fn session_id() -> String {
    hex(&random_bytes(16))
}

/// `prefix` + 16 base64url characters (96 bits).
pub fn prefixed_id(prefix: &str) -> String {
    format!("{prefix}{}", b64url(&random_bytes(12)))
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn sha256(bytes: &[u8]) -> Vec<u8> {
    Sha256::digest(bytes).to_vec()
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    hex(&sha256(bytes))
}

/// Certificate pin: base64url, no padding, of SHA-256 over the DER.
pub fn cert_pin(der: &[u8]) -> String {
    b64url(&sha256(der))
}

/// Equality that does not stop at the first differing byte.
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shapes() {
        assert_eq!(secret_256().len(), 43);
        assert_eq!(session_id().len(), 32);
        assert!(prefixed_id("d_").starts_with("d_"));
        assert_eq!(prefixed_id("d_").len(), 18);
        assert_ne!(secret_256(), secret_256());
    }

    #[test]
    fn sha256_known_value() {
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            cert_pin(b"abc"),
            "ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0"
        );
    }

    #[test]
    fn constant_time() {
        assert!(constant_time_eq(b"abc", b"abc"));
        assert!(!constant_time_eq(b"abc", b"abd"));
        assert!(!constant_time_eq(b"abc", b"ab"));
    }
}
