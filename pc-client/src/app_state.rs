use crate::MainWindow;
use crate::audio::DefaultAudioBackend;
use crate::identity::load_or_create_client_identity;
use crate::protocol::ProtocolHandler;
use sha2::{Digest, Sha256};
use slint::Weak;
use std::fs;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::AsyncReadExt;
use tokio::sync::Mutex;
use tracing::{error, info};

pub trait AsyncStream: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send {}
impl<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send> AsyncStream for T {}

#[derive(Debug)]
struct TofuVerifier {
    pin_path: PathBuf,
    provider: Arc<rustls::crypto::CryptoProvider>,
}

impl TofuVerifier {
    fn new() -> Self {
        let mut path = dirs::config_dir().unwrap_or_else(|| std::env::current_dir().unwrap());
        path.push("project-m");
        fs::create_dir_all(&path).ok();
        path.push("pinned_cert.sha256");
        let provider = rustls::crypto::CryptoProvider::get_default()
            .cloned()
            .unwrap_or_else(|| Arc::new(rustls::crypto::aws_lc_rs::default_provider()));
        Self {
            pin_path: path,
            provider,
        }
    }
}

impl rustls::client::danger::ServerCertVerifier for TofuVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &rustls::pki_types::CertificateDer<'_>,
        _intermediates: &[rustls::pki_types::CertificateDer<'_>],
        _server_name: &rustls::pki_types::ServerName<'_>,
        _ocsp_response: &[u8],
        _now: rustls::pki_types::UnixTime,
    ) -> Result<rustls::client::danger::ServerCertVerified, rustls::Error> {
        let mut hasher = Sha256::new();
        hasher.update(end_entity.as_ref());
        let hash = hasher.finalize();
        let hash_hex = hex::encode(hash);

        if let Ok(pinned) = fs::read_to_string(&self.pin_path) {
            if pinned.trim() == hash_hex {
                Ok(rustls::client::danger::ServerCertVerified::assertion())
            } else {
                Err(rustls::Error::General(format!(
                    "The phone's identity certificate has changed, so the connection was refused.\n\
                     Pinned:   {}\n\
                     Received: {}\n\
                     If you reinstalled or reset Sonus, or paired a different phone, remove the pin \
                     file and reconnect. If none of those happened, do not clear the pin.\n\
                     Pin file: {}",
                    pinned.trim(),
                    hash_hex,
                    self.pin_path.display()
                )))
            }
        } else {
            // No pin exists yet (TOFU). We persist the pin once the phone approves ("OK").
            Ok(rustls::client::danger::ServerCertVerified::assertion())
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &rustls::pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &rustls::pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

/// Orchestrates the application state, managing the client connection and UI synchronization.
#[allow(clippy::type_complexity)]
pub struct AppState {
    ui: Weak<MainWindow>,
    connection_task: Arc<
        Mutex<
            Option<(
                tokio::task::JoinHandle<()>,
                tokio::sync::oneshot::Sender<()>,
            )>,
        >,
    >,
}

impl AppState {
    /// Creates a new AppState.
    pub fn new(ui: Weak<MainWindow>) -> Self {
        Self {
            ui,
            connection_task: Arc::new(Mutex::new(None)),
        }
    }

    /// Starts connection logic.
    pub fn connect(&self, port: u16, is_usb: bool, server_ip: String) {
        let connection_task = self.connection_task.clone();

        let ui_weak_task = self.ui.clone();
        tokio::spawn(async move {
            // Cancel existing connection if any
            {
                let mut task_opt = connection_task.lock().await;
                if let Some((handle, tx)) = task_opt.take() {
                    info!("Cancelling existing connection...");
                    let _ = tx.send(());
                    let _ = handle.await;
                }

                let (tx, mut rx) = tokio::sync::oneshot::channel::<()>();
                let ui_weak_run = ui_weak_task.clone();
                let server_ip_clone = server_ip.clone();
                let handle = tokio::spawn(async move {
                    let mut retry_count = 0;
                    const MAX_RETRIES: u32 = 5;

                    loop {
                        let res = Self::run_connection(
                            port,
                            is_usb,
                            server_ip_clone.clone(),
                            ui_weak_run.clone(),
                            &mut rx,
                        )
                        .await;

                        match res {
                            Ok(_) => {
                                // Clean exit (disconnect requested)
                                let _ = slint::invoke_from_event_loop({
                                    let ui_weak = ui_weak_run.clone();
                                    move || {
                                        if let Some(ui) = ui_weak.upgrade() {
                                            ui.set_is_connected(false);
                                            ui.set_status_text("Disconnected".into());
                                            ui.set_volume_level(0.0);
                                        }
                                    }
                                });
                                break;
                            }
                            Err(e) => {
                                let err_str = e.to_string();
                                let no_retry = err_str.contains("declined on phone")
                                    || err_str.contains("Approval timed out")
                                    || err_str.contains("identity certificate has changed");
                                error!(
                                    "Connection error: {}. Retry {}/{}",
                                    err_str,
                                    retry_count + 1,
                                    MAX_RETRIES
                                );

                                if no_retry || rx.try_recv().is_ok() || retry_count >= MAX_RETRIES {
                                    let _ = slint::invoke_from_event_loop(move || {
                                        if let Some(ui) = ui_weak_run.upgrade() {
                                            ui.set_is_connected(false);
                                            ui.set_status_text(
                                                format!("Error: {}", err_str).into(),
                                            );
                                        }
                                    });
                                    break;
                                }

                                retry_count += 1;
                                let _ = slint::invoke_from_event_loop({
                                    let ui_weak = ui_weak_run.clone();
                                    move || {
                                        if let Some(ui) = ui_weak.upgrade() {
                                            ui.set_status_text(
                                                format!("Retrying ({})...", retry_count).into(),
                                            );
                                        }
                                    }
                                });
                                tokio::time::sleep(Duration::from_secs(2)).await;
                            }
                        }
                    }
                });
                *task_opt = Some((handle, tx));
            }
        });
    }

    /// Stops and disconnects the active stream.
    pub fn disconnect(&self) {
        let connection_task = self.connection_task.clone();
        tokio::spawn(async move {
            let mut task_opt = connection_task.lock().await;
            if let Some((handle, tx)) = task_opt.take() {
                info!("Disconnecting client...");
                let _ = tx.send(());
                let _ = handle.await;
            }
        });
    }

    async fn run_connection(
        port: u16,
        is_usb: bool,
        server_ip: String,
        ui_weak: Weak<MainWindow>,
        stop_rx: &mut tokio::sync::oneshot::Receiver<()>,
    ) -> anyhow::Result<()> {
        let status_msg = if is_usb {
            "Connecting via USB...".to_string()
        } else {
            format!("Connecting to {}...", server_ip)
        };

        let _ = slint::invoke_from_event_loop({
            let ui_weak = ui_weak.clone();
            move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_status_text(status_msg.into());
                }
            }
        });

        // Set up ADB port forwarding if USB mode is active
        let _adb_cleanup = if is_usb {
            let adb_path = if cfg!(target_os = "windows") {
                "adb".to_string()
            } else {
                std::process::Command::new("which")
                    .arg("adb")
                    .output()
                    .ok()
                    .and_then(|o| String::from_utf8(o.stdout).ok())
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| "/usr/bin/adb".to_string())
            };

            info!(
                "Configuring ADB port forwarding (PC -> Phone) for port {} using {}...",
                port, adb_path
            );

            // Proactively remove any existing dangling bindings to avoid "Address already in use" errors
            let mut remove_cmd = tokio::process::Command::new(&adb_path);
            remove_cmd.args(["forward", "--remove", &format!("tcp:{}", port)]);
            #[cfg(windows)]
            remove_cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
            let _ = remove_cmd.output().await;

            let mut forward_cmd = tokio::process::Command::new(&adb_path);
            forward_cmd.args([
                "forward",
                &format!("tcp:{}", port),
                &format!("tcp:{}", port),
            ]);
            #[cfg(windows)]
            forward_cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
            let out = forward_cmd.output().await?;

            if !out.status.success() {
                return Err(anyhow::anyhow!(
                    "ADB forward command failed: {}",
                    String::from_utf8_lossy(&out.stderr)
                ));
            }

            Some(scopeguard::guard((port, adb_path), |(p, adb_cmd)| {
                info!("Removing ADB port forwarding...");
                let mut cleanup_cmd = std::process::Command::new(&adb_cmd);
                cleanup_cmd.args(["forward", "--remove", &format!("tcp:{}", p)]);
                #[cfg(windows)]
                {
                    use std::os::windows::process::CommandExt;
                    cleanup_cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
                }
                let _ = cleanup_cmd.output();
            }))
        } else {
            None
        };

        let mut stop_fut = stop_rx;

        let target_addr = if is_usb {
            format!("127.0.0.1:{}", port)
        } else {
            format!("{}:{}", server_ip, port)
        };

        info!("Connecting to Android device at {}...", target_addr);

        let tcp_stream = tokio::select! {
            res = tokio::net::TcpStream::connect(&target_addr) => res?,
            _ = &mut stop_fut => {
                info!("Connection attempt cancelled.");
                return Ok(());
            }
        };
        let peer_addr = tcp_stream.peer_addr()?;
        tcp_stream.set_nodelay(true)?;

        let identity = load_or_create_client_identity()?;
        let config = rustls::ClientConfig::builder()
            .dangerous()
            .with_custom_certificate_verifier(std::sync::Arc::new(TofuVerifier::new()))
            .with_client_auth_cert(vec![identity.cert_der], identity.key_der)?;
        let connector = tokio_rustls::TlsConnector::from(std::sync::Arc::new(config));
        let ip_str = if is_usb {
            "127.0.0.1"
        } else {
            server_ip.as_str()
        };
        let domain = rustls::pki_types::ServerName::try_from(ip_str)
            .unwrap_or_else(|_| rustls::pki_types::ServerName::try_from("localhost").unwrap())
            .to_owned();

        info!("Initiating mTLS handshake...");
        let tls_stream = tokio::select! {
            res = connector.connect(domain, tcp_stream) => res?,
            _ = &mut stop_fut => {
                info!("Connection cancelled during TLS handshake.");
                return Ok(());
            }
        };

        // Capture the peer certificate fingerprint while the TLS stream is still concrete.
        // Persist it only after Sonus replies "OK" (approved).
        let peer_cert_sha256 = tls_stream
            .get_ref()
            .1
            .peer_certificates()
            .and_then(|certs| certs.first())
            .map(|end_entity| {
                let mut hasher = Sha256::new();
                hasher.update(end_entity.as_ref());
                hex::encode(hasher.finalize())
            });

        let mut stream: Box<dyn AsyncStream> = Box::new(tls_stream);

        if !is_usb {
            let _ = slint::invoke_from_event_loop({
                let ui_weak = ui_weak.clone();
                move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_status_text("Waiting for approval on phone...".into());
                    }
                }
            });
        }

        // Wait for Sonus's 2-byte trust decision ("OK" = approved, "NO" = declined).
        // USB connections and previously trusted Wi-Fi PCs reply "OK" immediately.
        let mut decision = [0u8; 2];
        let decision_res = tokio::select! {
            res = tokio::time::timeout(Duration::from_secs(35), stream.read_exact(&mut decision)) => res,
            _ = &mut stop_fut => {
                info!("Connection cancelled while waiting for approval.");
                return Ok(());
            }
        };
        match decision_res {
            Ok(Ok(_)) if &decision == b"OK" => {
                info!("Peer approved connection.");
            }
            Ok(Ok(_)) if &decision == b"NO" => {
                return Err(anyhow::anyhow!("Connection declined on phone"));
            }
            Ok(Ok(_)) => {
                return Err(anyhow::anyhow!(
                    "Unexpected approval response from phone: {:?}",
                    decision
                ));
            }
            Ok(Err(e)) => {
                return Err(anyhow::anyhow!(
                    "Connection closed before approval reply: {}",
                    e
                ));
            }
            Err(_) => {
                return Err(anyhow::anyhow!("Approval timed out on phone"));
            }
        }

        // Persist the phone's TOFU server certificate pin after approval.
        if let Some(hash_hex) = peer_cert_sha256 {
            let mut path = dirs::config_dir().unwrap_or_else(|| std::env::current_dir().unwrap());
            path.push("project-m");
            if let Err(e) = std::fs::create_dir_all(&path) {
                error!("Could not create {}: {}", path.display(), e);
            }
            let pin_path = path.join("pinned_cert.sha256");
            let changed = fs::read_to_string(&pin_path)
                .map(|existing| existing.trim() != hash_hex)
                .unwrap_or(true);
            if changed {
                info!("Pinning server certificate: {}", hash_hex);
                if let Err(e) = std::fs::write(&pin_path, &hash_hex) {
                    error!("Could not write {}: {}", pin_path.display(), e);
                }
            }
        }

        info!("Connection established with {}", peer_addr);

        let _ = slint::invoke_from_event_loop({
            let ui_weak = ui_weak.clone();
            let peer = peer_addr.to_string();
            move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_is_connected(true);
                    ui.set_status_text(format!("Connected to {}", peer).into());
                }
            }
        });

        // Initialize virtual source sink at 48kHz
        let sink = DefaultAudioBackend::new("Lampyris-Virtual-Mic".to_string(), 48000)?;
        let mut protocol = ProtocolHandler::new(stream);

        // 960 bytes = 480 samples of 16-bit Mono @ 48kHz
        let mut buf = [0u8; 960];
        let mut float_buf = Vec::with_capacity(480);

        loop {
            tokio::select! {
                biased;

                _ = &mut stop_fut => {
                    info!("Disconnect requested, exiting stream loop.");
                    return Ok(());
                }

                res = protocol.read_audio_packet(&mut buf) => {
                    match res {
                        Ok(0) => continue,
                        Ok(n) => {
                            // Convert s16le bytes to f32 samples
                            convert_s16_to_f32(&buf[..n], &mut float_buf);

                            // Calculate peak amplitude for the UI progress indicator
                            let peak_vol = calculate_peak_amplitude(&float_buf);

                            // Push raw samples into the platform virtual microphone sink
                            sink.push_samples(&float_buf);

                            // Push peak volume level to Slint UI
                            let _ = slint::invoke_from_event_loop({
                                let ui_weak = ui_weak.clone();
                                move || {
                                    if let Some(ui) = ui_weak.upgrade() {
                                        ui.set_volume_level(peak_vol);
                                    }
                                }
                            });
                        }
                        Err(e) => {
                            // Drop the meter to zero and tell the user the link is gone, so the
                            // UI does not freeze at the last peak while we reconnect.
                            let _ = slint::invoke_from_event_loop({
                                let ui_weak = ui_weak.clone();
                                move || {
                                    if let Some(ui) = ui_weak.upgrade() {
                                        ui.set_volume_level(0.0);
                                        ui.set_status_text("Connection lost, reconnecting...".into());
                                    }
                                }
                            });
                            return Err(anyhow::anyhow!("Stream read error: {}", e));
                        }
                    }
                }
            }
        }
    }
}

/// Converts little-endian 16-bit PCM bytes into normalized f32 audio samples.
fn convert_s16_to_f32(s16_bytes: &[u8], dst: &mut Vec<f32>) {
    dst.clear();
    for &chunk in s16_bytes.as_chunks::<2>().0 {
        let sample = i16::from_le_bytes(chunk);
        dst.push(sample as f32 / 32768.0);
    }
}

/// Computes the peak amplitude (max absolute value) in a slice of audio samples.
fn calculate_peak_amplitude(samples: &[f32]) -> f32 {
    let mut max = 0.0f32;
    for &s in samples {
        max = max.max(s.abs());
    }
    max
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::client::danger::ServerCertVerifier;

    #[test]
    fn tofu_verifier_enforces_pin_and_exposes_provider_schemes() {
        let tmp = std::env::temp_dir().join(format!("lampyris_tofu_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let pin_path = tmp.join("pinned_cert.sha256");

        let cert_a = rcgen::generate_simple_self_signed(vec!["localhost".to_string()]).unwrap();
        let cert_b = rcgen::generate_simple_self_signed(vec!["localhost".to_string()]).unwrap();

        let mut hasher = Sha256::new();
        hasher.update(cert_a.cert.der().as_ref());
        fs::write(&pin_path, hex::encode(hasher.finalize())).unwrap();

        let verifier = TofuVerifier {
            pin_path,
            provider: Arc::new(rustls::crypto::aws_lc_rs::default_provider()),
        };

        let server_name = rustls::pki_types::ServerName::try_from("localhost").unwrap();
        let now = rustls::pki_types::UnixTime::now();

        assert!(
            verifier
                .verify_server_cert(cert_a.cert.der(), &[], &server_name, &[], now)
                .is_ok(),
            "pinned certificate should be accepted"
        );
        assert!(
            verifier
                .verify_server_cert(cert_b.cert.der(), &[], &server_name, &[], now)
                .is_err(),
            "mismatched certificate must be rejected"
        );
        assert!(
            verifier
                .supported_verify_schemes()
                .contains(&rustls::SignatureScheme::ECDSA_NISTP256_SHA256)
        );

        let _ = fs::remove_dir_all(&tmp);
    }
}
