//! The daemon's self-signed ECDSA P-256 certificate and its TLS 1.3 config.

use std::fs;
use std::io;
use std::path::Path;
use std::sync::Arc;

use agy_pocket_core::ids;
use agy_pocket_core::pairing::write_private;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};

pub struct Identity {
    pub cert_der: Vec<u8>,
    pub key_der: Vec<u8>,
}

impl Identity {
    /// Load `cert.der` / `key.der` from `dir`, or make and save a new pair
    /// (both 0600).
    pub fn load_or_create(dir: &Path) -> io::Result<Identity> {
        let (cert_path, key_path) = (dir.join("cert.der"), dir.join("key.der"));
        if let (Ok(cert_der), Ok(key_der)) = (fs::read(&cert_path), fs::read(&key_path)) {
            return Ok(Identity { cert_der, key_der });
        }
        let key = rcgen::KeyPair::generate_for(&rcgen::PKCS_ECDSA_P256_SHA256)
            .map_err(io::Error::other)?;
        let mut params = rcgen::CertificateParams::new(vec!["agy-pocket".to_string()])
            .map_err(io::Error::other)?;
        params
            .distinguished_name
            .push(rcgen::DnType::CommonName, "agy-pocket");
        let cert = params.self_signed(&key).map_err(io::Error::other)?;
        let id = Identity {
            cert_der: cert.der().to_vec(),
            key_der: key.serialize_der(),
        };
        write_private(&key_path, &id.key_der)?;
        write_private(&cert_path, &id.cert_der)?;
        Ok(id)
    }

    /// The pin phones check: base64url(SHA-256(cert DER)).
    pub fn pin(&self) -> String {
        ids::cert_pin(&self.cert_der)
    }

    pub fn server_config(&self) -> io::Result<Arc<rustls::ServerConfig>> {
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let config = rustls::ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .map_err(io::Error::other)?
            .with_no_client_auth()
            .with_single_cert(
                vec![CertificateDer::from(self.cert_der.clone())],
                PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(self.key_der.clone())),
            )
            .map_err(io::Error::other)?;
        Ok(Arc::new(config))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn creates_once_and_persists_private() {
        let dir = tempfile::tempdir().unwrap();
        let a = Identity::load_or_create(dir.path()).unwrap();
        let b = Identity::load_or_create(dir.path()).unwrap();
        assert_eq!(a.cert_der, b.cert_der);
        assert_eq!(a.pin(), b.pin());
        assert_eq!(a.pin().len(), 43);
        for f in ["cert.der", "key.der"] {
            let mode = fs::metadata(dir.path().join(f))
                .unwrap()
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(mode, 0o600, "{f}");
        }
        a.server_config().unwrap();
    }
}
