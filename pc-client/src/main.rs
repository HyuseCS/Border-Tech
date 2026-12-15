#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod app_state;
mod audio;
mod identity;
mod protocol;

use crate::app_state::AppState;
use clap::Parser;
use slint::ComponentHandle;
use std::sync::Arc;
use tracing::{Level, info};

slint::include_modules!();

#[derive(Parser, Debug)]
#[command(author, version, about, long_about = None)]
struct Args {
    /// Port number to connect on (default 47999)
    #[arg(short, long, default_value_t = 47999)]
    port: u16,

    /// Enable debug logging
    #[arg(short, long)]
    debug: bool,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let args = Args::parse();

    let log_level = if args.debug {
        Level::DEBUG
    } else {
        Level::INFO
    };

    let mut log_dir = dirs::data_local_dir().unwrap_or_else(std::env::temp_dir);
    log_dir.push("lampyris");
    std::fs::create_dir_all(&log_dir).ok();
    log_dir.push("lampyris.log");
    let log_file = std::fs::File::create(&log_dir).unwrap_or_else(|_| {
        let fallback = std::env::temp_dir().join("lampyris.log");
        std::fs::File::create(&fallback).expect("failed to create log file")
    });

    let subscriber = tracing_subscriber::fmt()
        .with_max_level(log_level)
        .with_writer(log_file)
        .with_ansi(false)
        .finish();

    tracing::subscriber::set_global_default(subscriber).expect("setting default subscriber failed");

    info!("Starting Lampyris Client");

    let ui = MainWindow::new()?;
    let ui_weak = ui.as_weak();

    // Set default port and platform audio footer in the UI
    ui.set_port(args.port.to_string().into());
    #[cfg(target_os = "linux")]
    ui.set_audio_backend_label("PipeWire Native".into());
    #[cfg(target_os = "windows")]
    ui.set_audio_backend_label("Windows Virtual Mic".into());

    let app_state = Arc::new(AppState::new(ui_weak.clone()));
    let app_state_clone = app_state.clone();

    ui.on_connect_clicked(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let port_str = ui.get_port().to_string();
            let is_usb = ui.get_is_usb();
            let server_ip = ui.get_android_ip().to_string();
            let port = port_str.parse::<u16>().unwrap_or(47999);
            app_state_clone.connect(port, is_usb, server_ip);
        }
    });

    let app_state_disc = app_state.clone();
    ui.on_disconnect_clicked(move || {
        app_state_disc.disconnect();
    });

    // Handle Graceful Shutdown
    let app_state_shutdown = app_state.clone();
    tokio::spawn(async move {
        if tokio::signal::ctrl_c().await.is_ok() {
            info!("Received Ctrl+C, shutting down...");
            app_state_shutdown.disconnect();
            let _ = slint::invoke_from_event_loop(|| {
                slint::quit_event_loop().unwrap();
            });
        }
    });

    ui.run()?;

    // Final cleanup after UI exits
    app_state.disconnect();
    info!("Lampyris Client exited");

    Ok(())
}
