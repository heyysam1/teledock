//! Tele Dock desktop shell: window, tray, and commands backed by
//! tele-dock-core.

use serde::Serialize;
use std::collections::HashMap;
use std::io::Write;
use std::net::UdpSocket;
use std::path::{Path, PathBuf};
use std::sync::mpsc;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, Manager, State, WindowEvent};
use tele_dock_core::adb::{AdbDevice, UsbStart};
use tele_dock_core::keyboard::codes;
use tele_dock_core::pairing::fingerprint_short_from_hex;
use tele_dock_core::protocol::{
    AckPayload, ConnectionStatePayload, ErrorPayload, FeatureStatePayload, HelloPayload,
    KeyboardSetTextPayload, MessageType, PingPayload, PROTOCOL_VERSION,
};
use tele_dock_core::settings::{Language, Settings};
use tele_dock_core::storage::{PairedDevice, Store};
use tele_dock_core::{
    BluetoothAvailability, BluetoothDeviceInfo, DesktopServer, InjectOptions, KeyboardContext,
    KeyboardHub, KeyboardOutcome, KeyboardQueue, KeyboardReceiver, Session, SessionWriter,
    StreamKind, DEFAULT_PORT,
};

struct AppState {
    server: Arc<DesktopServer>,
    /// Pending pairing confirmations: id -> answer channel.
    pending_confirms: Arc<Mutex<HashMap<u64, mpsc::Sender<bool>>>>,
    tray_status: Mutex<Option<MenuItem<tauri::Wry>>>,
    tray_keyboard: Mutex<Option<MenuItem<tauri::Wry>>>,
    tray_microphone: Mutex<Option<MenuItem<tauri::Wry>>>,
    tray_webcam: Mutex<Option<MenuItem<tauri::Wry>>>,
    tray_open: Mutex<Option<MenuItem<tauri::Wry>>>,
    tray_settings: Mutex<Option<MenuItem<tauri::Wry>>>,
    tray_quit: Mutex<Option<MenuItem<tauri::Wry>>>,
    hub: KeyboardHub,
    /// Kept alive for the app's lifetime; sessions submit through clones.
    #[allow(dead_code)]
    queue: Arc<KeyboardQueue>,
    /// Live session writers by device id (feature_state pushes, acks).
    writers: Arc<Mutex<HashMap<String, (u64, SessionWriter)>>>,
    keyboard: Arc<Mutex<KeyboardUiState>>,
    bluetooth: BluetoothAvailability,
}

/// Real keyboard/connection state for the Keyboard screen and Home.
#[derive(Serialize, Clone, Default)]
struct KeyboardUiState {
    connected: bool,
    device_id: Option<String>,
    phone_name: Option<String>,
    pc_name: String,
    /// "wifi" | "bluetooth" | "usb" when connected.
    transport: Option<String>,
    latency_ms: Option<u64>,
    feature_on: bool,
    /// Live Input mirror text (top-anchored in the UI).
    mirror: String,
    /// Last keyboard error code (keyboard_busy, elevated_window,...).
    error_code: Option<String>,
    bluetooth_available: bool,
    /// Session owning this UI state; another session must not tear it down.
    #[serde(skip)]
    session_id: u64,
}

/// What the Pairing screen needs. `qr_payload` is the exact JSON the phone
/// scans; `code` is the 6-digit manual-entry code for the same offer.
#[derive(Serialize)]
struct PairingInfo {
    code: String,
    qr_payload: String,
    pc_name: String,
    fingerprint: String,
    fingerprint_short: String,
    host: String,
    port: u16,
    expires_at_ms: Option<i64>,
    /// Pairing lock state: while locked the screen shows the locked state
    /// with a countdown instead of a QR/code that cannot pair.
    locked: bool,
    locked_until_ms: Option<i64>,
    /// PC address on the USB-tethering subnet when one is actually present
    /// (192.168.42.x); None means tethering is not up.
    usb_host: Option<String>,
    bluetooth_available: bool,
}

#[derive(Serialize, Clone)]
struct PairingRequestEvent {
    id: u64,
    phone_name: String,
    phone_fingerprint_short: String,
    pc_fingerprint_short: String,
    pattern: String,
    /// When this confirmation stops waiting (60s), for the UI countdown.
    expires_at_ms: i64,
}

#[derive(Serialize)]
struct ConnectionStateInfo {
    connected_device_ids: Vec<String>,
}

#[tauri::command]
fn get_settings(state: State<'_, AppState>) -> Settings {
    state.server.settings()
}

#[tauri::command]
fn set_settings(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    settings: Settings,
) -> Result<(), String> {
    let mode_changed = state.server.settings().keyboard_mode != settings.keyboard_mode;
    state
        .server
        .update_settings(settings)
        .map_err(|e| e.to_string())?;
    if mode_changed {
        // The phone re-baselines on mode switch; no held diff will come.
        state.hub.clear_mirror_shadow();
    }
    push_settings(&state.writers, &state.server.settings());
    // Tray labels follow the (possibly new) UI language immediately.
    refresh_connection_ui(&app, &state.server);
    Ok(())
}

/// Push settings_sync to every connected phone writer.
fn push_settings(writers: &Arc<Mutex<HashMap<String, (u64, SessionWriter)>>>, settings: &Settings) {
    for (_, writer) in writers.lock().unwrap().values_mut() {
        let _ = writer.send_payload(MessageType::SettingsSync, settings);
    }
}

/// Fresh transport facts for the Pairing tabs (USB address, Bluetooth
/// availability) without rotating the pairing offer.
#[derive(Serialize)]
struct TransportInfo {
    usb_host: Option<String>,
    bluetooth_available: bool,
    /// Why the Bluetooth listener last failed, when it did. The pairing
    /// tab shows a plain version; debug mode shows this verbatim.
    bluetooth_error: Option<String>,
}

#[tauri::command]
fn get_transport_info(state: State<'_, AppState>) -> TransportInfo {
    TransportInfo {
        usb_host: usb_tethering_host(),
        bluetooth_available: state.bluetooth.is_available(),
        bluetooth_error: state.bluetooth.last_error(),
    }
}

/// Bluetooth tab facts: listener state, whether Windows has a radio at
/// all, and the devices Windows knows (plus a live inquiry when asked).
#[derive(Serialize)]
struct BluetoothInfo {
    available: bool,
    radio_present: bool,
    radio_name: Option<String>,
    error: Option<String>,
    devices: Vec<BluetoothDeviceInfo>,
}

#[tauri::command]
async fn get_bluetooth_info(
    state: State<'_, AppState>,
    inquiry: bool,
) -> Result<BluetoothInfo, String> {
    let bluetooth = state.bluetooth.clone();
    tauri::async_runtime::spawn_blocking(move || {
        #[cfg(windows)]
        let (radio_present, radio_name, devices) = {
            let radio = tele_dock_core::windows_bluetooth::bluetooth_radio();
            let devices = tele_dock_core::windows_bluetooth::list_bluetooth_devices(inquiry);
            (
                radio.is_some(),
                radio.map(|(name, _)| name).filter(|n| !n.is_empty()),
                devices,
            )
        };
        #[cfg(not(windows))]
        let (radio_present, radio_name, devices) = (false, None, Vec::new());
        BluetoothInfo {
            available: bluetooth.is_available(),
            radio_present,
            radio_name,
            error: bluetooth.last_error(),
            devices,
        }
    })
    .await
    .map_err(|e| e.to_string())
}

/// USB tab facts: the adb we would use and the devices it sees.
#[derive(Serialize)]
struct UsbInfo {
    adb_found: bool,
    adb_path: Option<String>,
    devices: Vec<UsbDeviceInfo>,
    error: Option<String>,
}

#[derive(Serialize)]
struct UsbDeviceInfo {
    serial: String,
    state: String,
    label: String,
    ready: bool,
    reverse_active: bool,
}

fn adb_for(app: &tauri::AppHandle, state: &AppState) -> Option<PathBuf> {
    let settings = state.server.settings();
    let exe_dir = std::env::current_exe()
        .ok()
        .and_then(|exe| exe.parent().map(|dir| dir.to_path_buf()));
    let resource_dir = app.path().resource_dir().ok();
    tele_dock_core::adb::find_adb(
        Some(settings.adb_path.as_str()),
        exe_dir.as_deref(),
        resource_dir.as_deref(),
    )
}

fn usb_port(state: &AppState) -> u16 {
    state
        .server
        .local_addr()
        .map(|addr| addr.port())
        .unwrap_or(DEFAULT_PORT)
}

#[tauri::command]
async fn get_usb_info(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
) -> Result<UsbInfo, String> {
    let adb = adb_for(&app, &state);
    let port = usb_port(&state);
    tauri::async_runtime::spawn_blocking(move || {
        let Some(adb) = adb else {
            return UsbInfo {
                adb_found: false,
                adb_path: None,
                devices: Vec::new(),
                error: None,
            };
        };
        let adb_path = Some(adb.to_string_lossy().to_string());
        match tele_dock_core::adb::list_devices(&adb) {
            Ok(devices) => UsbInfo {
                adb_found: true,
                adb_path,
                devices: devices
                    .into_iter()
                    .map(|device: AdbDevice| UsbDeviceInfo {
                        ready: device.is_ready(),
                        reverse_active: device.is_ready()
                            && tele_dock_core::adb::reverse_is_active(&adb, &device.serial, port),
                        serial: device.serial,
                        state: device.state,
                        label: device.label,
                    })
                    .collect(),
                error: None,
            },
            Err(error) => UsbInfo {
                adb_found: true,
                adb_path,
                devices: Vec::new(),
                error: Some(error),
            },
        }
    })
    .await
    .map_err(|e| e.to_string())
}

/// One-click USB start for one listed device: adb reverse + open the app
/// on the phone. Pairing still gates the session that follows.
#[tauri::command]
async fn start_usb(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    serial: String,
) -> Result<UsbStart, String> {
    let adb = adb_for(&app, &state).ok_or_else(|| "adb not found".to_string())?;
    let port = usb_port(&state);
    tauri::async_runtime::spawn_blocking(move || {
        tele_dock_core::adb::start_usb(&adb, &serial, port)
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn stop_usb(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    serial: String,
) -> Result<(), String> {
    let adb = adb_for(&app, &state).ok_or_else(|| "adb not found".to_string())?;
    let port = usb_port(&state);
    tauri::async_runtime::spawn_blocking(move || tele_dock_core::adb::stop_usb(&adb, &serial, port))
        .await
        .map_err(|e| e.to_string())?
}

/// Advanced-settings diagnostics (debug mode): the raw connection facts,
/// so a "not available" report carries its reason with it.
#[tauri::command]
async fn get_diagnostics(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
) -> Result<String, String> {
    let bluetooth = state.bluetooth.clone();
    let adb = adb_for(&app, &state);
    let port = usb_port(&state);
    tauri::async_runtime::spawn_blocking(move || {
        let mut lines = vec![
            format!("desktop port: {port}"),
            format!("bluetooth listener: {}", bluetooth.is_available()),
        ];
        if let Some(error) = bluetooth.last_error() {
            lines.push(format!("bluetooth error: {error}"));
        }
        #[cfg(windows)]
        {
            match tele_dock_core::windows_bluetooth::bluetooth_radio() {
                Some((name, address)) => lines.push(format!("bluetooth radio: {name} {address}")),
                None => lines.push("bluetooth radio: none found".into()),
            }
            let devices = tele_dock_core::windows_bluetooth::list_bluetooth_devices(false);
            lines.push(format!("bluetooth devices known: {}", devices.len()));
            for device in devices {
                lines.push(format!(
                    "  {} {} connected={} paired={}",
                    device.name, device.address, device.connected, device.authenticated
                ));
            }
        }
        match &adb {
            Some(adb) => {
                lines.push(format!("adb: {}", adb.display()));
                match tele_dock_core::adb::list_devices(adb) {
                    Ok(devices) => {
                        lines.push(format!("usb devices: {}", devices.len()));
                        for device in devices {
                            lines.push(format!(
                                "  {} {} {}",
                                device.label, device.serial, device.state
                            ));
                        }
                    }
                    Err(error) => lines.push(format!("adb devices error: {error}")),
                }
            }
            None => lines.push("adb: not found".into()),
        }
        lines.join("\n")
    })
    .await
    .map_err(|e| e.to_string())
}

/// Retry the Bluetooth listener (tab opened / Bluetooth turned on).
#[tauri::command]
fn retry_bluetooth(app: tauri::AppHandle, state: State<'_, AppState>) -> bool {
    attempt_bluetooth_listener(
        app,
        state.server.clone(),
        state.hub.clone(),
        state.queue.clone(),
        state.writers.clone(),
        state.keyboard.clone(),
        state.bluetooth.clone(),
    );
    state.bluetooth.wait_settled(Duration::from_secs(10))
}

/// Start a fresh pairing offer (5 min, one-time token) and return it.
#[tauri::command]
fn get_pairing_info(state: State<'_, AppState>) -> PairingInfo {
    let host = lan_host();
    let qr = state.server.start_pairing(&host);
    // One read for both fields, so they can never disagree at the moment the
    // lock lifts.
    let locked_until_ms = state.server.pairing_locked_until_ms();
    PairingInfo {
        code: qr.code.clone(),
        qr_payload: qr.to_json(),
        pc_name: qr.pc_name.clone(),
        fingerprint_short: fingerprint_short_from_hex(&qr.fingerprint),
        fingerprint: qr.fingerprint.clone(),
        host: qr.host.clone(),
        port: qr.port,
        expires_at_ms: state.server.pairing_expires_at_ms(),
        locked: locked_until_ms.is_some(),
        locked_until_ms,
        usb_host: usb_tethering_host(),
        bluetooth_available: state.bluetooth.is_available(),
    }
}

/// PC's own address on the Android USB-tethering subnet, found by asking the
/// OS which local address would route to the phone's tethering gateway
/// (192.168.42.129).
fn usb_tethering_host() -> Option<String> {
    let socket = UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("192.168.42.129:9").ok()?;
    let ip = socket.local_addr().ok()?.ip();
    if tele_dock_core::transport::is_usb_tethering_ip(ip) {
        Some(ip.to_string())
    } else {
        None
    }
}

#[tauri::command]
fn get_keyboard_state(state: State<'_, AppState>) -> KeyboardUiState {
    let mut snapshot = state.keyboard.lock().unwrap().clone();
    snapshot.mirror = state.hub.mirror();
    snapshot.error_code = state
        .hub
        .last_error_code()
        .map(|c| c.to_string())
        .or(snapshot.error_code);
    snapshot.bluetooth_available = state.bluetooth.is_available();
    snapshot
}

/// Keyboard feature on/off for the connected phone (desktop decides; the
/// phone is told via feature_state).
#[tauri::command]
fn set_keyboard_feature(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    on: bool,
) -> Result<bool, String> {
    let (device_id, session_id) = {
        let keyboard = state.keyboard.lock().unwrap();
        (
            keyboard
                .device_id
                .clone()
                .ok_or_else(|| "no phone connected".to_string())?,
            keyboard.session_id,
        )
    };
    let value = state
        .server
        .set_device_feature(&device_id, "keyboard", on)
        .map_err(|e| e.to_string())?
        .ok_or_else(|| "unknown device".to_string())?;
    if on {
        // Enabling from the desktop must also claim the keyboard slot for
        // the connected phone. Without this, a phone whose earlier claim
        // was rejected (feature was off) stayed unclaimed after the toggle
        // until its keyboard screen was re-entered, so text never arrived
        // even though the desktop showed the feature on.
        claim_keyboard_in_background(
            &state.server,
            &state.hub,
            &state.queue,
            &device_id,
            session_id,
            false,
        );
    } else {
        // Release as a queue barrier (session 0 = desktop-forced), never
        // directly on the hub: queued edits ahead of it are decided in wire
        // order.
        let _ = state.queue.submit_release(KeyboardContext::new(&device_id));
    }
    {
        let mut keyboard = state.keyboard.lock().unwrap();
        keyboard.feature_on = value;
    }
    if let Some((_, writer)) = state.writers.lock().unwrap().get_mut(&device_id) {
        let _ = writer.send_payload(
            MessageType::FeatureState,
            &FeatureStatePayload {
                feature: "keyboard".into(),
                on: value,
                mode: Some(mode_str(&state.server.settings()).into()),
            },
        );
    }
    emit_keyboard_state(&app, &state.hub, &state.keyboard, &state.bluetooth);
    refresh_connection_ui(&app, &state.server);
    Ok(value)
}

/// Desktop Live Input box edit: Clear All (empty text), deleting a
/// selection, or paste. The replacement goes to the phone box; in Live
/// mode the phone holds the diff until its next local edit, because Tele
/// Dock is the foreground window right now and an immediate injection
/// would land here instead of the target app. The mirror updates at once
/// (hub shadow reconciles the held diff when it lands).
#[tauri::command]
fn set_keyboard_text(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    text: String,
) -> Result<(), String> {
    if tele_dock_core::grapheme::grapheme_count(&text) > 4000 {
        return Err("text too long".into());
    }
    // A capped mirror no longer equals the phone box; an edit derived
    // from it would truncate the box. Clear All stays safe.
    if state.hub.mirror_capped() && !text.is_empty() {
        return Err("mirror truncated".into());
    }
    let device_id = {
        let keyboard = state.keyboard.lock().unwrap();
        if keyboard.connected {
            keyboard.device_id.clone()
        } else {
            None
        }
    };
    let live = matches!(
        state.server.settings().keyboard_mode,
        tele_dock_core::settings::KeyboardMode::Live
    );
    if let Some(device_id) = device_id {
        let mut writers = state.writers.lock().unwrap();
        if let Some((_, writer)) = writers.get_mut(&device_id) {
            writer
                .send_payload(
                    MessageType::KeyboardSetText,
                    &KeyboardSetTextPayload { text: text.clone() },
                )
                .map_err(|e| e.to_string())?;
        }
    }
    state.hub.set_mirror(&text, live);
    emit_keyboard_state(&app, &state.hub, &state.keyboard, &state.bluetooth);
    Ok(())
}

fn mode_str(settings: &Settings) -> &'static str {
    match settings.keyboard_mode {
        tele_dock_core::settings::KeyboardMode::Live => "live",
        tele_dock_core::settings::KeyboardMode::Compose => "compose",
    }
}

fn emit_keyboard_state(
    app: &tauri::AppHandle,
    hub: &KeyboardHub,
    keyboard: &Arc<Mutex<KeyboardUiState>>,
    bluetooth: &BluetoothAvailability,
) {
    let mut snapshot = keyboard.lock().unwrap().clone();
    snapshot.mirror = hub.mirror();
    if let Some(code) = hub.last_error_code() {
        snapshot.error_code = Some(code.to_string());
    }
    snapshot.bluetooth_available = bluetooth.is_available();
    let _ = app.emit("keyboard-state", snapshot);
}

/// Real live-session state for Home / Devices (never a dummy).
#[tauri::command]
fn get_connection_state(state: State<'_, AppState>) -> ConnectionStateInfo {
    ConnectionStateInfo {
        connected_device_ids: state.server.connected_device_ids(),
    }
}

/// Answer a pairing confirmation shown in the UI.
#[tauri::command]
fn respond_pairing(state: State<'_, AppState>, id: u64, accept: bool) {
    if let Some(sender) = state.pending_confirms.lock().unwrap().remove(&id) {
        let _ = sender.send(accept);
    }
}

#[tauri::command]
fn list_devices(state: State<'_, AppState>) -> Vec<PairedDevice> {
    state.server.devices()
}

#[tauri::command]
fn revoke_device(state: State<'_, AppState>, id: String) -> Result<bool, String> {
    state.server.revoke(&id).map_err(|e| e.to_string())
}

/// Permanently forget a revoked device (core refuses active devices).
#[tauri::command]
fn delete_device(state: State<'_, AppState>, id: String) -> Result<bool, String> {
    state.server.delete_device(&id).map_err(|e| e.to_string())
}

/// LAN address the phone should dial, via the UDP-connect trick (no packet is
/// sent).
fn lan_host() -> String {
    UdpSocket::bind("0.0.0.0:0")
        .and_then(|s| {
            s.connect("8.8.8.8:80")?;
            s.local_addr()
        })
        .map(|a| a.ip().to_string())
        .unwrap_or_else(|_| "127.0.0.1".to_string())
}

fn pc_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "Tele Dock".to_string())
}

/// Tray labels come from the same i18n files as the UI (en/bn complete; the
/// other 13 languages fall back to English ).
fn tray_label(lang: Language, key: &str) -> String {
    let raw = match lang {
        Language::En => include_str!("../../src/i18n/en.json"),
        Language::Bn => include_str!("../../src/i18n/bn.json"),
        Language::Hi => include_str!("../../src/i18n/hi.json"),
        Language::Ur => include_str!("../../src/i18n/ur.json"),
        Language::Ar => include_str!("../../src/i18n/ar.json"),
        Language::Es => include_str!("../../src/i18n/es.json"),
        Language::Fr => include_str!("../../src/i18n/fr.json"),
        Language::De => include_str!("../../src/i18n/de.json"),
        Language::Pt => include_str!("../../src/i18n/pt.json"),
        Language::Ru => include_str!("../../src/i18n/ru.json"),
        Language::Zh => include_str!("../../src/i18n/zh.json"),
        Language::Ja => include_str!("../../src/i18n/ja.json"),
        Language::Ko => include_str!("../../src/i18n/ko.json"),
        Language::Id => include_str!("../../src/i18n/id.json"),
        Language::Tr => include_str!("../../src/i18n/tr.json"),
    };
    serde_json::from_str::<serde_json::Value>(raw)
        .ok()
        .and_then(|v| v.get(key).and_then(|s| s.as_str()).map(str::to_string))
        .unwrap_or_else(|| key.to_string())
}

/// Startup log: `<app data>/logs/startup.log`, one timestamped line per
/// milestone, plus every frontend boot error forwarded by boot.js. This is
/// the evidence trail for the black-window reports: if the UI ever fails to
/// appear again, the last lines say exactly how far startup got.
static LOG_PATH: OnceLock<PathBuf> = OnceLock::new();
static LOG_LOCK: Mutex<()> = Mutex::new(());

fn init_startup_log(data_dir: &Path) {
    if LOG_PATH.get().is_some() {
        return;
    }
    let log_dir = data_dir.join("logs");
    if std::fs::create_dir_all(&log_dir).is_err() {
        return;
    }
    let path = log_dir.join("startup.log");
    // Keep one previous generation; never let the log grow without bound.
    if std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0) > 512_000 {
        let _ = std::fs::rename(&path, log_dir.join("startup.old.log"));
    }
    if LOG_PATH.set(path).is_ok() {
        startup_log(&format!(
            "=== Tele Dock {} starting (os: {}) ===",
            env!("CARGO_PKG_VERSION"),
            std::env::consts::OS
        ));
    }
}

fn startup_log(message: &str) {
    let Some(path) = LOG_PATH.get() else { return };
    let _guard = LOG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    if let Ok(mut file) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)
    {
        let _ = writeln!(file, "[{}] {}", tele_dock_core::protocol::now_ms(), message);
    }
}

/// Frontend boot/runtime errors (boot.js) land in the startup log. No
/// AppState dependency: this must work even if setup is still running.
#[tauri::command]
fn frontend_log(app: tauri::AppHandle, level: String, message: String) {
    if LOG_PATH.get().is_none() {
        if let Ok(dir) = app.path().app_data_dir() {
            init_startup_log(&dir);
        }
    }
    let message: String = message.chars().take(2000).collect();
    startup_log(&format!("frontend[{level}]: {message}"));
}

/// Only this repo's release pages may be opened from the update
/// banner. The URL arrives from the GitHub API via the frontend, so it
/// is re-checked here: exact prefix, and a character set with nothing
/// a shell could act on (no spaces, quotes, &, %, ^, ...).
fn is_release_url(url: &str) -> bool {
    const PREFIX: &str = "https://github.com/heyysam1/teledock/releases/";
    let Some(rest) = url.strip_prefix(PREFIX) else {
        return false;
    };
    !rest.is_empty()
        && rest
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '.' | '_' | '~' | '/' | '+'))
}

/// Open a Tele Dock release page in the user's browser (update banner
/// Download). The webview itself never navigates away from the app.
#[tauri::command]
fn open_release_page(url: String) -> Result<(), String> {
    if !is_release_url(&url) {
        return Err("not a Tele Dock release page".to_string());
    }
    #[cfg(target_os = "windows")]
    let spawned = std::process::Command::new("cmd")
        .args(["/C", "start", "", &url])
        .spawn();
    #[cfg(target_os = "macos")]
    let spawned = std::process::Command::new("open").arg(&url).spawn();
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    let spawned = std::process::Command::new("xdg-open").arg(&url).spawn();
    spawned.map(|_| ()).map_err(|e| e.to_string())
}

/// Download and install the signed update named by latest.json on the
/// latest GitHub release (Tauri updater). Returns false when the
/// updater finds nothing newer; errors when it cannot run at all —
/// most importantly until the signing keypair exists and a signed
/// release is published, because signature verification against
/// plugins.updater.pubkey cannot be disabled. The frontend then falls
/// back to opening the release page. Progress is emitted as whole
/// percents on "update-progress".
#[tauri::command]
async fn install_update(app: tauri::AppHandle) -> Result<bool, String> {
    use std::sync::atomic::{AtomicBool, Ordering};
    use tauri_plugin_updater::UpdaterExt;

    static INSTALLING: AtomicBool = AtomicBool::new(false);
    if INSTALLING.swap(true, Ordering::SeqCst) {
        return Err("update already downloading".to_string());
    }
    let result = async {
        let updater = app.updater().map_err(|e| e.to_string())?;
        let Some(update) = updater.check().await.map_err(|e| e.to_string())? else {
            return Ok(false);
        };
        startup_log(&format!(
            "updater: downloading signed update {}",
            update.version
        ));
        let progress_app = app.clone();
        let mut downloaded: u64 = 0;
        let mut last_percent: u64 = u64::MAX;
        update
            .download_and_install(
                move |chunk_length, content_length| {
                    downloaded += chunk_length as u64;
                    if let Some(total) = content_length {
                        if total > 0 {
                            let percent = (downloaded.saturating_mul(100) / total).min(100);
                            if percent != last_percent {
                                last_percent = percent;
                                let _ = progress_app.emit("update-progress", percent);
                            }
                        }
                    }
                },
                || {
                    startup_log("updater: download finished, installing");
                },
            )
            .await
            .map_err(|e| e.to_string())?;
        startup_log("updater: update installed");
        // Windows: the installer has already taken over and this
        // process is about to exit. Elsewhere, restart into the new
        // version ourselves.
        #[cfg(not(target_os = "windows"))]
        app.restart();
        Ok(true)
    }
    .await;
    INSTALLING.store(false, Ordering::SeqCst);
    if let Err(error) = &result {
        startup_log(&format!("updater: install failed: {error}"));
    }
    result
}

#[cfg(test)]
mod release_url_tests {
    use super::is_release_url;

    #[test]
    fn accepts_only_this_repos_release_pages() {
        assert!(is_release_url(
            "https://github.com/heyysam1/teledock/releases/tag/v0.1.4"
        ));
        assert!(is_release_url(
            "https://github.com/heyysam1/teledock/releases/latest"
        ));
        assert!(!is_release_url(
            "https://github.com/heyysam1/teledock/releases/"
        ));
        assert!(!is_release_url(
            "https://github.com/someone-else/teledock/releases/tag/v9"
        ));
        assert!(!is_release_url(
            "https://github.com/heyysam1/teledock/issues/1"
        ));
        assert!(!is_release_url(
            "http://github.com/heyysam1/teledock/releases/latest"
        ));
    }

    #[test]
    fn rejects_shell_metacharacters() {
        for bad in [
            "https://github.com/heyysam1/teledock/releases/tag/v1&calc",
            "https://github.com/heyysam1/teledock/releases/tag/v1%PATH%",
            "https://github.com/heyysam1/teledock/releases/tag/v1^calc",
            "https://github.com/heyysam1/teledock/releases/tag/v1 calc",
            "https://github.com/heyysam1/teledock/releases/tag/v1\"calc",
        ] {
            assert!(!is_release_url(bad), "{bad}");
        }
    }
}

/// app.js rendered its first frame. Log it (proof the UI is alive) and make
/// sure the window is actually shown, unless the user asked for a
/// minimized launch.
#[tauri::command]
fn frontend_ready(app: tauri::AppHandle) {
    startup_log("frontend ready: first render done");
    let launch_minimized = app
        .try_state::<AppState>()
        .map(|state| state.server.settings().launch_minimized)
        .unwrap_or(false);
    if !launch_minimized {
        show_main(&app);
    }
}

fn show_main(app: &tauri::AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.set_focus();
    }
}

/// Refresh tray status + notify the UI from the real session state.
fn refresh_connection_ui(app: &tauri::AppHandle, server: &DesktopServer) {
    let connected = server.connected_device_ids();
    let devices = server.devices();
    let lang = server.settings().language;
    let label = connected
        .first()
        .and_then(|id| devices.iter().find(|d| &d.id == id))
        .map(|d| tray_label(lang, "home_connected").replace("{phone}", &d.name))
        .unwrap_or_else(|| tray_label(lang, "home_no_phone"));
    if let Some(state) = app.try_state::<AppState>() {
        if let Some(item) = state.tray_status.lock().unwrap().as_ref() {
            let _ = item.set_text(label);
        }
        // Tray keyboard row carries the real feature state.
        let keyboard_label = match connected.first() {
            Some(id) => format!(
                "{} — {}",
                tray_label(lang, "feature_keyboard"),
                tray_label(
                    lang,
                    if server.device_feature(id, "keyboard") {
                        "feature_on"
                    } else {
                        "feature_off"
                    },
                )
            ),
            None => format!(
                "{} — {}",
                tray_label(lang, "feature_keyboard"),
                tray_label(lang, "feature_waiting")
            ),
        };
        if let Some(item) = state.tray_keyboard.lock().unwrap().as_ref() {
            let _ = item.set_text(keyboard_label);
        }
        // Static rows relabel too, so a language change reaches the tray
        // without a restart.
        let waiting = tray_label(lang, "feature_waiting");
        for (slot, text) in [
            (
                &state.tray_microphone,
                format!("{} — {}", tray_label(lang, "feature_microphone"), waiting),
            ),
            (
                &state.tray_webcam,
                format!("{} — {}", tray_label(lang, "feature_webcam"), waiting),
            ),
            (&state.tray_open, tray_label(lang, "tray_open")),
            (&state.tray_settings, tray_label(lang, "tray_settings")),
            (&state.tray_quit, tray_label(lang, "tray_quit")),
        ] {
            if let Some(item) = slot.lock().unwrap().as_ref() {
                let _ = item.set_text(text);
            }
        }
    }
    let _ = app.emit("connection-changed", connected);
}

/// Queue context for one session: identity plus the live feature/revocation
/// check the worker re-runs at process time.
fn keyboard_ctx(server: &Arc<DesktopServer>, device_id: &str, session_id: u64) -> KeyboardContext {
    let settings = server.settings();
    let live_server = server.clone();
    KeyboardContext {
        device_id: device_id.to_string(),
        session_id,
        feature_on: server.device_feature(device_id, "keyboard"),
        live_check: Some(Arc::new(move |id: &str| {
            tele_dock_core::keyboard::LiveCheck {
                feature_on: live_server.device_feature(id, "keyboard"),
                revoked: live_server
                    .devices()
                    .iter()
                    .find(|d| d.id == id)
                    .map(|d| d.revoked)
                    .unwrap_or(true),
            }
        })),
        options: InjectOptions {
            newline: settings.newline_behavior,
            paste_long_text: settings.keyboard_paste_long_text,
        },
        per_app_enabled: settings.keyboard_per_app_enabled,
        app_rules: server.keyboard_app_rules(),
    }
}

/// Desktop wiring for the background keyboard claim (policy in core
/// `submit_background_claim`): claim on session connect and on feature
/// enable, so the keyboard works on any desktop page and in the tray,
/// without the Keyboard page being open.
fn claim_keyboard_in_background(
    server: &Arc<DesktopServer>,
    hub: &KeyboardHub,
    queue: &Arc<KeyboardQueue>,
    device_id: &str,
    session_id: u64,
    only_if_free: bool,
) -> bool {
    tele_dock_core::submit_background_claim(
        hub,
        queue,
        keyboard_ctx(server, device_id, session_id),
        server.device_feature(device_id, "keyboard"),
        only_if_free,
    )
}

/// One authenticated phone session: hello, ping/pong latency, settings_sync,
/// feature_state, and keyboard messages into the ordered injection queue (ack
/// only after injection).
#[allow(clippy::too_many_arguments)]
fn serve_session(
    app: tauri::AppHandle,
    server: Arc<DesktopServer>,
    session: Session,
    hub: KeyboardHub,
    queue: Arc<KeyboardQueue>,
    writers: Arc<Mutex<HashMap<String, (u64, SessionWriter)>>>,
    keyboard: Arc<Mutex<KeyboardUiState>>,
    bluetooth: BluetoothAvailability,
) {
    let device_id = session.peer_id.clone().unwrap_or_default();
    let phone_name = session.peer_name.clone();
    let transport = session.transport_kind;
    let session_id = session.conn_id;
    if let Ok(writer) = session.writer() {
        writers
            .lock()
            .unwrap()
            .insert(device_id.clone(), (session_id, writer));
    }
    {
        // A second session must not overwrite the first session's UI state;
        // same-device reconnect replaces its own.
        let mut state = keyboard.lock().unwrap();
        if !state.connected || state.device_id.as_deref() == Some(device_id.as_str()) {
            state.connected = true;
            state.session_id = session_id;
            state.device_id = Some(device_id.clone());
            state.phone_name = Some(phone_name.clone());
            state.pc_name = pc_name();
            state.transport = Some(transport.as_str().to_string());
            state.latency_ms = None;
            state.feature_on = server.device_feature(&device_id, "keyboard");
            state.error_code = None;
        }
    }
    refresh_connection_ui(&app, &server);
    emit_keyboard_state(&app, &hub, &keyboard, &bluetooth);
    // Background claim: the keyboard works from connect, on any desktop
    // page and in the tray, without the desktop Keyboard page being open
    // and without waiting for the phone's keyboard-screen claim.
    claim_keyboard_in_background(&server, &hub, &queue, &device_id, session_id, true);

    let (mut reader, mut writer) = session.split();

    // Desktop-initiated ping every 2s; the pong echo gives the real round-
    // trip latency shown in the pill/tray.
    if let Ok(mut ping_writer) = writer.try_clone() {
        std::thread::spawn(move || loop {
            std::thread::sleep(Duration::from_secs(2));
            let sent = tele_dock_core::protocol::now_ms();
            if ping_writer
                .send_payload(MessageType::Ping, &PingPayload { sent_at_ms: sent })
                .is_err()
            {
                break;
            }
        });
    }

    loop {
        let env = match reader.recv(&mut writer) {
            Ok(env) => env,
            Err(_) => break,
        };
        let result: tele_dock_core::Result<u64> = match env.msg_type {
            MessageType::Hello => {
                let feature_on = server.device_feature(&device_id, "keyboard");
                writer
                    .send_payload(
                        MessageType::Hello,
                        &HelloPayload {
                            device_name: pc_name(),
                            app_version: env!("CARGO_PKG_VERSION").to_string(),
                            protocol_version: PROTOCOL_VERSION,
                            features: [
                                ("keyboard".to_string(), feature_on),
                                ("microphone".to_string(), false),
                                ("webcam".to_string(), false),
                            ]
                            .into_iter()
                            .collect(),
                        },
                    )
                    .and_then(|_| {
                        writer.send_payload(MessageType::SettingsSync, &server.settings())
                    })
                    .and_then(|_| {
                        writer.send_payload(
                            MessageType::FeatureState,
                            &FeatureStatePayload {
                                feature: "keyboard".into(),
                                on: feature_on,
                                mode: Some(mode_str(&server.settings()).into()),
                            },
                        )
                    })
                    .and_then(|_| {
                        writer.send_payload(
                            MessageType::ConnectionState,
                            &ConnectionStatePayload {
                                active: transport.as_str().to_string(),
                                latency_ms: keyboard.lock().unwrap().latency_ms,
                            },
                        )
                    })
            }
            MessageType::Ping => writer.send(MessageType::Pong, env.payload.clone()),
            MessageType::Pong => {
                if let Ok(pong) = env.payload_as::<PingPayload>() {
                    let latency =
                        (tele_dock_core::protocol::now_ms() - pong.sent_at_ms).max(0) as u64;
                    {
                        let mut state = keyboard.lock().unwrap();
                        if state.session_id == session_id {
                            state.latency_ms = Some(latency);
                        }
                    }
                    emit_keyboard_state(&app, &hub, &keyboard, &bluetooth);
                }
                Ok(0)
            }
            MessageType::SettingsSync => match env.payload_as::<Settings>() {
                Ok(remote) => {
                    let mode_before = server.settings().keyboard_mode;
                    match server.merge_remote_settings(&remote) {
                        Ok(merged) => {
                            if merged.keyboard_mode != mode_before {
                                // Phone re-baselined on mode switch; a held
                                // desktop-edit diff will never come.
                                hub.clear_mirror_shadow();
                            }
                            let _ = app.emit("settings-updated", merged.clone());
                            writer.send_payload(MessageType::SettingsSync, &merged)
                        }
                        Err(e) => Err(e),
                    }
                }
                Err(e) => Err(e),
            },
            MessageType::FeatureState => {
                // Phone entering/leaving the keyboard screen claims or
                // releases the one keyboard slot.
                match env.payload_as::<FeatureStatePayload>() {
                    Ok(state) if state.feature == "keyboard" => {
                        let ctx = keyboard_ctx(&server, &device_id, session_id);
                        if state.on {
                            queue.submit_claim(ctx).map(|()| 0)
                        } else {
                            queue.submit_release(ctx).map(|()| 0)
                        }
                    }
                    _ => Ok(0),
                }
            }
            MessageType::TextInsert | MessageType::Key | MessageType::Edit => {
                let ctx = keyboard_ctx(&server, &device_id, session_id);
                match queue.submit(env, ctx) {
                    Ok(()) => Ok(0),
                    Err(e) => Err(e),
                }
            }
            _ => Ok(0),
        };
        if result.is_err() {
            break;
        }
    }
    // Session over: release the keyboard claim, drop the writer, and clear
    // measured state so no stale latency/name stays on screen.
    let owns_writer = writers
        .lock()
        .unwrap()
        .get(&device_id)
        .map(|(id, _)| *id == session_id)
        .unwrap_or(false);
    if owns_writer {
        writers.lock().unwrap().remove(&device_id);
    }
    // Release through the queue, stamped with this session: edits queued
    // before the disconnect still land in wire order, and if a reconnect
    // already re-claimed.
    let _ = queue.submit_release(keyboard_ctx(&server, &device_id, session_id));
    {
        let mut state = keyboard.lock().unwrap();
        if state.session_id == session_id {
            *state = KeyboardUiState {
                pc_name: pc_name(),
                ..Default::default()
            };
        }
    }
    drop(reader);
    drop(writer);
    refresh_connection_ui(&app, &server);
    emit_keyboard_state(&app, &hub, &keyboard, &bluetooth);
}

/// Tell the UI Bluetooth availability changed (bind settled or the accept
/// loop died) so the Pairing tab refreshes immediately instead of showing the
/// stale state until the next tab open.
fn emit_transport_changed(
    app: &tauri::AppHandle,
    hub: &KeyboardHub,
    keyboard: &Arc<Mutex<KeyboardUiState>>,
    bluetooth: &BluetoothAvailability,
) {
    emit_keyboard_state(app, hub, keyboard, bluetooth);
    let _ = app.emit("transport-changed", bluetooth.is_available());
}

/// Attempt the Bluetooth RFCOMM listener bind (Windows only; elsewhere
/// Bluetooth stays unavailable).
#[allow(clippy::too_many_arguments)]
fn attempt_bluetooth_listener(
    app: tauri::AppHandle,
    server: Arc<DesktopServer>,
    hub: KeyboardHub,
    queue: Arc<KeyboardQueue>,
    writers: Arc<Mutex<HashMap<String, (u64, SessionWriter)>>>,
    keyboard: Arc<Mutex<KeyboardUiState>>,
    bluetooth: BluetoothAvailability,
) {
    #[cfg(windows)]
    {
        if !bluetooth.begin_attempt() {
            return;
        }
        let listener = match tele_dock_core::windows_bluetooth::BluetoothListener::bind() {
            Ok(listener) => {
                bluetooth.mark_available();
                emit_transport_changed(&app, &hub, &keyboard, &bluetooth);
                listener
            }
            Err(e) => {
                eprintln!("bluetooth listener unavailable: {e}");
                startup_log(&format!("bluetooth listener unavailable: {e}"));
                bluetooth.mark_failed_with(e.to_string());
                emit_transport_changed(&app, &hub, &keyboard, &bluetooth);
                return;
            }
        };
        std::thread::spawn(move || {
            let mut failures = tele_dock_core::transport::AcceptFailureTracker::new(5);
            loop {
                match listener.accept() {
                    Ok(stream) => {
                        failures.record_success();
                        let s = server.clone();
                        let app_handle = app.clone();
                        let hub = hub.clone();
                        let queue = queue.clone();
                        let writers = writers.clone();
                        let keyboard = keyboard.clone();
                        let bluetooth = bluetooth.clone();
                        std::thread::spawn(move || {
                            if let Ok(session) =
                                s.handle_stream(Box::new(stream), StreamKind::Bluetooth)
                            {
                                serve_session(
                                    app_handle, s, session, hub, queue, writers, keyboard,
                                    bluetooth,
                                );
                            }
                        });
                    }
                    Err(e) => {
                        if failures.record_error() {
                            eprintln!("bluetooth accept loop dead: {e}");
                            bluetooth.mark_listener_dead();
                            emit_transport_changed(&app, &hub, &keyboard, &bluetooth);
                            break;
                        }
                        std::thread::sleep(Duration::from_millis(500));
                    }
                }
            }
        });
    }
    #[cfg(not(windows))]
    {
        let _ = (app, server, hub, queue, writers, keyboard, bluetooth);
    }
}

/// Startup attempt on a background thread so a slow Bluetooth stack never
/// delays the window; tab-open retries run synchronously.
#[allow(clippy::too_many_arguments)]
fn spawn_bluetooth_listener(
    app: tauri::AppHandle,
    server: Arc<DesktopServer>,
    hub: KeyboardHub,
    queue: Arc<KeyboardQueue>,
    writers: Arc<Mutex<HashMap<String, (u64, SessionWriter)>>>,
    keyboard: Arc<Mutex<KeyboardUiState>>,
    bluetooth: BluetoothAvailability,
) {
    std::thread::spawn(move || {
        attempt_bluetooth_listener(app, server, hub, queue, writers, keyboard, bluetooth)
    });
}

pub fn run() {
    // A panic after the log is up must leave a trace, not a silent window.
    let default_hook = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        startup_log(&format!("panic: {info}"));
        default_hook(info);
    }));
    tauri::Builder::default()
        .plugin(tauri_plugin_updater::Builder::new().build())
        .on_page_load(|_window, payload| {
            startup_log(&format!(
                "page load {:?}: {}",
                payload.event(),
                payload.url()
            ));
        })
        .setup(|app| {
            let data_dir = app.path().app_data_dir()?;
            std::fs::create_dir_all(&data_dir)?;
            init_startup_log(&data_dir);
            startup_log("setup: start");
            let store = Store::load(&data_dir.join("store.json"), &pc_name()).map_err(|e| {
                startup_log(&format!("setup: store load failed: {e}"));
                e.to_string()
            })?;
            startup_log("setup: store loaded");
            // Fixed port so code-only pairing only needs the PC's IP and
            // reconnect can dial the stored address.
            let server = Arc::new(
                DesktopServer::bind(&format!("0.0.0.0:{DEFAULT_PORT}"), store).or_else(|e| {
                    startup_log(&format!(
                        "setup: fixed port {DEFAULT_PORT} unavailable ({e}); using ephemeral"
                    ));
                    eprintln!("fixed port {DEFAULT_PORT} unavailable ({e}); using ephemeral");
                    let store = Store::load(&data_dir.join("store.json"), &pc_name())
                        .map_err(|e| e.to_string())?;
                    DesktopServer::bind("0.0.0.0:0", store).map_err(|e| e.to_string())
                })?,
            );
            startup_log(&format!(
                "setup: server bound on {:?}",
                server.local_addr().ok()
            ));
            let settings = server.settings();
            let pending_confirms: Arc<Mutex<HashMap<u64, mpsc::Sender<bool>>>> =
                Arc::new(Mutex::new(HashMap::new()));

            // Keyboard receiver queue: one worker thread injects in wire
            // order; ack/error goes back only after injection.
            let hub = KeyboardHub::new();
            let writers: Arc<Mutex<HashMap<String, (u64, SessionWriter)>>> =
                Arc::new(Mutex::new(HashMap::new()));
            let keyboard_state: Arc<Mutex<KeyboardUiState>> =
                Arc::new(Mutex::new(KeyboardUiState {
                    pc_name: pc_name(),
                    ..Default::default()
                }));
            let bluetooth = BluetoothAvailability::new();
            let queue = {
                let app_handle = app.handle().clone();
                let writers = writers.clone();
                let hub = hub.clone();
                let receiver_hub = hub.clone();
                let keyboard_state = keyboard_state.clone();
                let bluetooth = bluetooth.clone();
                let outcome_server = server.clone();
                let on_outcome = move |ctx: &KeyboardContext, outcome: KeyboardOutcome| {
                    match &outcome {
                        KeyboardOutcome::Applied { seq } => {
                            // Ack only to the originating session.
                            if let Some((session_id, writer)) =
                                writers.lock().unwrap().get_mut(&ctx.device_id)
                            {
                                if *session_id == ctx.session_id {
                                    let _ = writer.send_payload(
                                        MessageType::Ack,
                                        &AckPayload { acked_seq: *seq },
                                    );
                                }
                            }
                        }
                        KeyboardOutcome::Rejected {
                            seq,
                            code,
                            message,
                            applied,
                        } => {
                            if let Some((session_id, writer)) =
                                writers.lock().unwrap().get_mut(&ctx.device_id)
                            {
                                if *session_id == ctx.session_id {
                                    let _ = writer.send_payload(
                                        MessageType::Error,
                                        &ErrorPayload {
                                            code: code.to_string(),
                                            message: message.clone(),
                                            seq: Some(*seq),
                                            applied_backspaces: (applied.backspaces > 0)
                                                .then_some(applied.backspaces),
                                            applied_text: (!applied.text.is_empty())
                                                .then_some(applied.text.clone()),
                                            applied_keys: (applied.keys > 0)
                                                .then_some(applied.keys),
                                        },
                                    );
                                }
                            }
                            // Never raise/focus the desktop window for a
                            // keyboard rejection: the user is typing into
                            // another app, and stealing its cursor makes
                            // later text land in Tele Dock instead (the
                            // "open the Keyboard page first" ritual). The
                            // error already reaches the phone above and the
                            // desktop UI state via emit_keyboard_state.
                        }
                        KeyboardOutcome::Claimed => {
                            // Confirm the claim to the claiming session only;
                            // clears stale errors on the phone.
                            if let Some((session_id, writer)) =
                                writers.lock().unwrap().get_mut(&ctx.device_id)
                            {
                                if *session_id == ctx.session_id {
                                    let _ = writer.send_payload(
                                        MessageType::FeatureState,
                                        &FeatureStatePayload {
                                            feature: "keyboard".into(),
                                            on: true,
                                            mode: Some(mode_str(&outcome_server.settings()).into()),
                                        },
                                    );
                                }
                            }
                        }
                        KeyboardOutcome::ClaimRejected { code, message } => {
                            if let Some((session_id, writer)) =
                                writers.lock().unwrap().get_mut(&ctx.device_id)
                            {
                                if *session_id == ctx.session_id {
                                    let _ = writer.send_payload(
                                        MessageType::Error,
                                        &ErrorPayload {
                                            code: code.to_string(),
                                            message: message.clone(),
                                            seq: None,
                                            ..Default::default()
                                        },
                                    );
                                    if *code == codes::KEYBOARD_BUSY {
                                        let _ = writer.send_payload(
                                            MessageType::FeatureState,
                                            &FeatureStatePayload {
                                                feature: "keyboard".into(),
                                                on: false,
                                                mode: None,
                                            },
                                        );
                                    }
                                }
                            }
                        }
                        // Release barrier done; UI refresh below is the only
                        // reply.
                        KeyboardOutcome::Released => {}
                        KeyboardOutcome::Ignored => {}
                    }
                    emit_keyboard_state(&app_handle, &hub, &keyboard_state, &bluetooth);
                };
                #[cfg(windows)]
                let receiver = KeyboardReceiver::new(
                    receiver_hub.clone(),
                    tele_dock_core::windows_inject::WindowsInjector::new(),
                );
                #[cfg(not(windows))]
                let receiver = KeyboardReceiver::new(
                    receiver_hub.clone(),
                    tele_dock_core::MockInjector::new(),
                );
                Arc::new(KeyboardQueue::spawn(receiver, on_outcome))
            };

            app.manage(AppState {
                server: server.clone(),
                pending_confirms: pending_confirms.clone(),
                tray_status: Mutex::new(None),
                tray_keyboard: Mutex::new(None),
                tray_microphone: Mutex::new(None),
                tray_webcam: Mutex::new(None),
                tray_open: Mutex::new(None),
                tray_settings: Mutex::new(None),
                tray_quit: Mutex::new(None),
                hub: hub.clone(),
                queue: queue.clone(),
                writers: writers.clone(),
                keyboard: keyboard_state.clone(),
                bluetooth: bluetooth.clone(),
            });

            // Pairing confirmation: show the phone name + codes in the UI and
            // block this connection thread for the answer.
            {
                let app_handle = app.handle().clone();
                let pending = pending_confirms.clone();
                let next_id = Arc::new(std::sync::atomic::AtomicU64::new(1));
                server.set_confirm_handler(Arc::new(move |confirm| {
                    let id = next_id.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                    let (sender, receiver) = mpsc::channel::<bool>();
                    pending.lock().unwrap().insert(id, sender);
                    show_main(&app_handle);
                    let _ = app_handle.emit(
                        "pairing-request",
                        PairingRequestEvent {
                            id,
                            phone_name: confirm.phone_name.clone(),
                            phone_fingerprint_short: confirm.phone_fingerprint_short.clone(),
                            pc_fingerprint_short: confirm.pc_fingerprint_short.clone(),
                            pattern: confirm.pattern.to_string(),
                            expires_at_ms: tele_dock_core::protocol::now_ms() + 60_000,
                        },
                    );
                    let accepted = receiver
                        .recv_timeout(Duration::from_secs(60))
                        .unwrap_or(false);
                    pending.lock().unwrap().remove(&id);
                    accepted
                }));
            }

            // Accept loop: one thread per connection, so a silent peer
            // (handshake timeout in core) cannot block pairing.
            let accept_server = server.clone();
            let accept_app = app.handle().clone();
            {
                let hub = hub.clone();
                let queue = queue.clone();
                let writers = writers.clone();
                let keyboard_state = keyboard_state.clone();
                let bluetooth = bluetooth.clone();
                std::thread::spawn(move || loop {
                    match accept_server.accept_raw() {
                        Ok(stream) => {
                            let s = accept_server.clone();
                            let app_handle = accept_app.clone();
                            let hub = hub.clone();
                            let queue = queue.clone();
                            let writers = writers.clone();
                            let keyboard_state = keyboard_state.clone();
                            let bluetooth = bluetooth.clone();
                            std::thread::spawn(move || {
                                if let Ok(session) = s.handle_connection(stream) {
                                    serve_session(
                                        app_handle,
                                        s,
                                        session,
                                        hub,
                                        queue,
                                        writers,
                                        keyboard_state,
                                        bluetooth,
                                    );
                                }
                            });
                        }
                        Err(_) => std::thread::sleep(Duration::from_millis(200)),
                    }
                });
            }

            // Bluetooth RFCOMM listener (Windows): same Noise session and
            // pairing verification as TCP.
            spawn_bluetooth_listener(
                app.handle().clone(),
                server.clone(),
                hub.clone(),
                queue.clone(),
                writers.clone(),
                keyboard_state.clone(),
                bluetooth.clone(),
            );

            // Tray
            let lang = settings.language;
            let label = |key: &str| tray_label(lang, key);
            let status =
                MenuItem::with_id(app, "status", label("home_no_phone"), false, None::<&str>)?;
            let sep1 = PredefinedMenuItem::separator(app)?;
            let keyboard = MenuItem::with_id(
                app,
                "keyboard",
                format!(
                    "{} — {}",
                    label("feature_keyboard"),
                    label("feature_waiting")
                ),
                true,
                None::<&str>,
            )?;
            let microphone = MenuItem::with_id(
                app,
                "microphone",
                format!(
                    "{} — {}",
                    label("feature_microphone"),
                    label("feature_waiting")
                ),
                false,
                None::<&str>,
            )?;
            let webcam = MenuItem::with_id(
                app,
                "webcam",
                format!("{} — {}", label("feature_webcam"), label("feature_waiting")),
                false,
                None::<&str>,
            )?;
            let sep2 = PredefinedMenuItem::separator(app)?;
            let open = MenuItem::with_id(app, "open", label("tray_open"), true, None::<&str>)?;
            let settings_item =
                MenuItem::with_id(app, "settings", label("tray_settings"), true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", label("tray_quit"), true, None::<&str>)?;
            if let Some(state) = app.try_state::<AppState>() {
                *state.tray_status.lock().unwrap() = Some(status.clone());
                *state.tray_keyboard.lock().unwrap() = Some(keyboard.clone());
                *state.tray_microphone.lock().unwrap() = Some(microphone.clone());
                *state.tray_webcam.lock().unwrap() = Some(webcam.clone());
                *state.tray_open.lock().unwrap() = Some(open.clone());
                *state.tray_settings.lock().unwrap() = Some(settings_item.clone());
                *state.tray_quit.lock().unwrap() = Some(quit.clone());
            }
            let menu = Menu::with_items(
                app,
                &[
                    &status,
                    &sep1,
                    &keyboard,
                    &microphone,
                    &webcam,
                    &sep2,
                    &open,
                    &settings_item,
                    &quit,
                ],
            )?;

            let mut tray = TrayIconBuilder::with_id("main")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .tooltip("Tele Dock")
                .on_menu_event(|app, event| match event.id().as_ref() {
                    "open" => show_main(app),
                    "keyboard" => {
                        show_main(app);
                        let _ = app.emit("open-keyboard", ());
                    }
                    "settings" => {
                        show_main(app);
                        let _ = app.emit("open-settings", ());
                    }
                    "quit" => app.exit(0),
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        show_main(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray = tray.icon(icon.clone());
            }
            tray.build(app)?;
            startup_log("setup: tray built");

            // The window starts visible (tauri.conf.json): a window created
            // hidden and shown before WebView2 finished its first paint can
            // stay black forever. Only a minimized launch hides it, here,
            // after everything else is up.
            if settings.launch_minimized {
                if let Some(window) = app.get_webview_window("main") {
                    let _ = window.hide();
                }
                startup_log("setup: launch_minimized, window hidden");
            } else {
                show_main(app.handle());
                startup_log("setup: window shown");
            }
            startup_log("setup: done");
            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                let minimize = window
                    .app_handle()
                    .state::<AppState>()
                    .server
                    .settings()
                    .minimize_to_tray;
                if minimize {
                    api.prevent_close();
                    let _ = window.hide();
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_settings,
            set_settings,
            get_pairing_info,
            list_devices,
            revoke_device,
            delete_device,
            get_connection_state,
            respond_pairing,
            get_keyboard_state,
            set_keyboard_feature,
            set_keyboard_text,
            get_transport_info,
            retry_bluetooth,
            get_bluetooth_info,
            get_usb_info,
            start_usb,
            stop_usb,
            get_diagnostics,
            frontend_log,
            frontend_ready,
            open_release_page,
            install_update
        ])
        .run(tauri::generate_context!())
        .expect("error while running Tele Dock");
}

#[cfg(test)]
mod tests {
    use super::*;
    use tele_dock_core::protocol::Envelope;
    use tele_dock_core::{DesktopServer, MockInjector, PhoneClient, Store};

    /// Paired server + device id, for the background-claim tests.
    fn paired_server(tag: &str) -> (Arc<DesktopServer>, String) {
        let dir = std::env::temp_dir().join(format!(
            "tele-dock-desktop-test-{}-{tag}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let store = Store::load(&dir.join("store.json"), "Test-PC").unwrap();
        let server = Arc::new(DesktopServer::bind("127.0.0.1:0", store).unwrap());
        let qr = server.start_pairing("127.0.0.1");
        let accept = {
            let server = server.clone();
            std::thread::spawn(move || server.accept_one())
        };
        let phone = PhoneClient::new("Mock Phone").unwrap();
        let _client = phone.pair_with_qr(&qr).unwrap();
        let desktop = accept.join().unwrap().unwrap();
        (server, desktop.peer_id.clone().unwrap())
    }

    fn outcome_queue(hub: &KeyboardHub) -> (Arc<KeyboardQueue>, mpsc::Receiver<KeyboardOutcome>) {
        let (tx, outcomes) = mpsc::channel();
        let receiver = KeyboardReceiver::new(hub.clone(), MockInjector::new());
        let queue = Arc::new(KeyboardQueue::spawn(receiver, move |_ctx, outcome| {
            let _ = tx.send(outcome);
        }));
        (queue, outcomes)
    }

    #[test]
    fn settings_push_reaches_connected_phone() {
        let dir =
            std::env::temp_dir().join(format!("tele-dock-desktop-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let store = Store::load(&dir.join("store.json"), "Test-PC").unwrap();
        let server = Arc::new(DesktopServer::bind("127.0.0.1:0", store).unwrap());
        let qr = server.start_pairing("127.0.0.1");
        let accept = {
            let server = server.clone();
            std::thread::spawn(move || server.accept_one())
        };
        let phone = PhoneClient::new("Mock Phone").unwrap();
        let mut client = phone.pair_with_qr(&qr).unwrap();
        let desktop = accept.join().unwrap().unwrap();
        let writers: Arc<Mutex<HashMap<String, (u64, SessionWriter)>>> =
            Arc::new(Mutex::new(HashMap::from([(
                desktop.peer_id.clone().unwrap(),
                (desktop.conn_id, desktop.writer().unwrap()),
            )])));
        let mut settings = server.settings();
        settings.keyboard_mode = tele_dock_core::settings::KeyboardMode::Compose;
        push_settings(&writers, &settings);
        let env = client.recv().unwrap();
        assert_eq!(env.msg_type, MessageType::SettingsSync);
        let received: Settings = env.payload_as().unwrap();
        assert_eq!(
            received.keyboard_mode,
            tele_dock_core::settings::KeyboardMode::Compose
        );
    }

    // Background keyboard: connecting claims the slot from the desktop, so
    // phone text lands without the desktop Keyboard page being open and
    // without the phone's keyboard-screen claim ever being sent.
    #[test]
    fn background_claim_on_connect_lets_text_land_without_phone_claim() {
        let (server, device_id) = paired_server("bg-claim");
        let hub = KeyboardHub::new();
        let (queue, outcomes) = outcome_queue(&hub);
        assert!(claim_keyboard_in_background(
            &server, &hub, &queue, &device_id, 7, true
        ));
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Claimed);
        assert_eq!(hub.owner().as_deref(), Some(device_id.as_str()));
        // No phone feature_state claim was sent; the text still injects.
        queue
            .submit(
                Envelope::new(
                    MessageType::TextInsert,
                    1,
                    serde_json::json!({"text": "আমি"}),
                ),
                keyboard_ctx(&server, &device_id, 7),
            )
            .unwrap();
        assert_eq!(
            outcomes.recv().unwrap(),
            KeyboardOutcome::Applied { seq: 1 }
        );
        assert_eq!(hub.mirror(), "আমি");
    }

    #[test]
    fn background_claim_skips_feature_off_and_other_owner() {
        let (server, device_id) = paired_server("bg-claim-off");
        let hub = KeyboardHub::new();
        let (queue, outcomes) = outcome_queue(&hub);
        // Feature off on the desktop: no claim is queued at connect.
        server
            .set_device_feature(&device_id, "keyboard", false)
            .unwrap();
        assert!(!claim_keyboard_in_background(
            &server, &hub, &queue, &device_id, 7, true
        ));
        assert_eq!(hub.owner(), None);
        // Feature back on (the desktop toggle path claims explicitly), but
        // another phone already owns the slot: connect must not queue a
        // claim, and the explicit enable must not steal it either.
        server
            .set_device_feature(&device_id, "keyboard", true)
            .unwrap();
        hub.claim("other-phone").unwrap();
        assert!(!claim_keyboard_in_background(
            &server, &hub, &queue, &device_id, 7, true
        ));
        assert!(claim_keyboard_in_background(
            &server, &hub, &queue, &device_id, 7, false
        ));
        match outcomes.recv().unwrap() {
            KeyboardOutcome::ClaimRejected { code, .. } => {
                assert_eq!(code, codes::KEYBOARD_BUSY)
            }
            other => panic!("expected busy rejection, got {other:?}"),
        }
        assert_eq!(hub.owner().as_deref(), Some("other-phone"));
    }
}
