use anyhow::Context;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use std::fs;
use std::path::{Path, PathBuf};
use tracing::info;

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

    if cert_path.exists() && key_path.exists() {
        let cert_bytes = fs::read(&cert_path)
            .with_context(|| format!("Failed to read {}", cert_path.display()))?;
        let key_bytes = fs::read(&key_path)
            .with_context(|| format!("Failed to read {}", key_path.display()))?;
        if !cert_bytes.is_empty() && !key_bytes.is_empty() {
            return Ok(ClientIdentity {
                cert_der: CertificateDer::from(cert_bytes),
                key_der: PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key_bytes)),
            });
        }
    }

    fs::create_dir_all(dir)
        .with_context(|| format!("Failed to create identity dir {}", dir.display()))?;

    info!(
        "Generating persistent Lampyris client certificate in {}",
        dir.display()
    );
    let certified = rcgen::generate_simple_self_signed(vec!["lampyris.local".to_string()])
        .context("Failed to generate client identity certificate")?;

    let cert_bytes = certified.cert.der().as_ref().to_vec();
    let key_bytes = certified.signing_key.serialize_der();

    fs::write(&cert_path, &cert_bytes)
        .with_context(|| format!("Failed to write {}", cert_path.display()))?;
    write_private_key(&key_path, &key_bytes)?;

    Ok(ClientIdentity {
        cert_der: CertificateDer::from(cert_bytes),
        key_der: PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key_bytes)),
    })
}

fn write_private_key(path: &Path, key_bytes: &[u8]) -> anyhow::Result<()> {
    fs::write(path, key_bytes).with_context(|| format!("Failed to write {}", path.display()))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o600));
    }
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
}
