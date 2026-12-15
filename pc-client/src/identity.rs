use anyhow::Context;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use tracing::{info, warn};

pub struct ClientIdentity {
    pub cert_der: CertificateDer<'static>,
    pub key_der: PrivateKeyDer<'static>,
}

/// Loads the persisted PC client certificate/key from `{config_dir}/lampyris/`,
/// or generates and saves a new self-signed ECDSA identity on first run.
/// Sonus remembers this certificate's fingerprint after a one-tap Wi-Fi approval.
pub fn load_or_create_client_identity() -> anyhow::Result<ClientIdentity> {
    let mut dir = dirs::config_dir().unwrap_or_else(|| PathBuf::from("."));
    dir.push("lampyris");
    load_or_create_in_dir(&dir)
}

pub fn load_or_create_in_dir(dir: &Path) -> anyhow::Result<ClientIdentity> {
    let cert_path = dir.join("client_cert.der");
    let key_path = dir.join("client_key.der");

    if let Some(existing) = try_load_valid_pair(&cert_path, &key_path) {
        return Ok(existing);
    }

    fs::create_dir_all(dir)
        .with_context(|| format!("Failed to create identity dir {}", dir.display()))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(dir, fs::Permissions::from_mode(0o700))
            .with_context(|| format!("Failed to restrict permissions on {}", dir.display()))?;
    }

    info!(
        "Generating persistent Lampyris client certificate in {}",
        dir.display()
    );
    let certified = rcgen::generate_simple_self_signed(vec!["lampyris.local".to_string()])
        .context("Failed to generate client identity certificate")?;

    let cert_bytes = certified.cert.der().as_ref().to_vec();
    let key_bytes = certified.signing_key.serialize_der();

    let suffix = format!(
        "{}.{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    );
    let cert_tmp = dir.join(format!("client_cert.der.tmp.{suffix}"));
    let key_tmp = dir.join(format!("client_key.der.tmp.{suffix}"));

    write_file_secure(&key_tmp, &key_bytes, true)?;
    write_file_secure(&cert_tmp, &cert_bytes, false)?;

    // Publish key then cert via atomic renames so partial writes are never observed.
    fs::rename(&key_tmp, &key_path)
        .with_context(|| format!("Failed to publish {}", key_path.display()))?;
    if let Err(e) = fs::rename(&cert_tmp, &cert_path) {
        let _ = fs::remove_file(&cert_tmp);
        return Err(e).with_context(|| format!("Failed to publish {}", cert_path.display()));
    }

    Ok(ClientIdentity {
        cert_der: CertificateDer::from(cert_bytes),
        key_der: PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key_bytes)),
    })
}

fn try_load_valid_pair(cert_path: &Path, key_path: &Path) -> Option<ClientIdentity> {
    if !cert_path.exists() || !key_path.exists() {
        return None;
    }
    let cert_bytes = fs::read(cert_path).ok()?;
    let key_bytes = fs::read(key_path).ok()?;
    if cert_bytes.is_empty() || key_bytes.is_empty() {
        return None;
    }

    // Validate that the loaded certificate and private key match before returning.
    let provider = rustls::crypto::CryptoProvider::get_default()
        .cloned()
        .unwrap_or_else(|| std::sync::Arc::new(rustls::crypto::aws_lc_rs::default_provider()));
    let check_cert = CertificateDer::from(cert_bytes.clone());
    let check_key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key_bytes.clone()));
    if let Err(e) = rustls::sign::CertifiedKey::from_der(vec![check_cert], check_key, &provider) {
        warn!(
            "Persisted client identity is corrupt or mismatched ({}); regenerating",
            e
        );
        return None;
    }

    Some(ClientIdentity {
        cert_der: CertificateDer::from(cert_bytes),
        key_der: PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key_bytes)),
    })
}

fn write_file_secure(path: &Path, bytes: &[u8], secret: bool) -> anyhow::Result<()> {
    let mut opts = fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(if secret { 0o600 } else { 0o644 });
    }
    let mut file = opts
        .open(path)
        .with_context(|| format!("Failed to create {}", path.display()))?;
    file.write_all(bytes)
        .with_context(|| format!("Failed to write {}", path.display()))?;
    file.sync_all()
        .with_context(|| format!("Failed to sync {}", path.display()))?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_persists_and_reloads_client_identity() {
        let tmp = std::env::temp_dir().join(format!("lampyris_id_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);

        let first = load_or_create_in_dir(&tmp).expect("first generation should succeed");
        let second = load_or_create_in_dir(&tmp).expect("reload should succeed");

        assert_eq!(first.cert_der.as_ref(), second.cert_der.as_ref());
        assert_eq!(first.key_der.secret_der(), second.key_der.secret_der());

        // Verify the identity is accepted by rustls ClientConfig builder
        let _cfg = rustls::ClientConfig::builder()
            .with_root_certificates(rustls::RootCertStore::empty())
            .with_client_auth_cert(vec![second.cert_der], second.key_der)
            .expect("rustls should accept generated client cert/key");

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn regenerates_when_cert_and_key_mismatch() {
        let tmp =
            std::env::temp_dir().join(format!("lampyris_id_mismatch_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();

        let pair_a = rcgen::generate_simple_self_signed(vec!["a.local".to_string()]).unwrap();
        let pair_b = rcgen::generate_simple_self_signed(vec!["b.local".to_string()]).unwrap();
        fs::write(tmp.join("client_cert.der"), pair_a.cert.der().as_ref()).unwrap();
        fs::write(
            tmp.join("client_key.der"),
            pair_b.signing_key.serialize_der(),
        )
        .unwrap();

        let recovered = load_or_create_in_dir(&tmp).expect("should regenerate mismatched pair");
        assert_ne!(recovered.cert_der.as_ref(), pair_a.cert.der().as_ref());

        let _ = fs::remove_dir_all(&tmp);
    }
}
