//! Desktop TCP server: pairing offer, handshake + authentication, revoke.

use crate::error::{CoreError, Result};
use crate::noise::{responder_handshake_timed, Pattern};
use crate::pairing::{fingerprint_hex, fingerprint_short, PairingManager, QrPayload};
use crate::protocol::{now_ms, MessageType, PairRequestPayload, PairResultPayload};
use crate::session::Session;
use crate::settings::Settings;
use crate::storage::{PairedDevice, Store};
use crate::transport::{classify, StreamKind, TransportStream};
use std::collections::HashMap;
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// Fixed desktop port so code-only pairing only needs the PC's IP address.
pub const DEFAULT_PORT: u16 = 47110;
/// Handshake + first transport message must arrive within this window.
pub const DEFAULT_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
/// XX message 3 waits for the human on the phone to compare fingerprints and
/// confirm, so it gets human time instead of the handshake window.
pub const DEFAULT_XX_CONFIRM_TIMEOUT: Duration = Duration::from_secs(60);
/// Cap on simultaneous unauthenticated connections.
pub const MAX_PENDING_HANDSHAKES: usize = 16;

/// What the desktop confirmation UI shows before a new phone is paired.
#[derive(Debug, Clone)]
pub struct PairingConfirm {
    pub phone_name: String,
    pub phone_id: String,
    pub phone_fingerprint_short: String,
    pub pc_fingerprint_short: String,
    /// "ik" (QR) or "xx" (code-only).
    pub pattern: &'static str,
}

pub type ConfirmHandler = Arc<dyn Fn(&PairingConfirm) -> bool + Send + Sync>;

pub struct DesktopServer {
    listener: TcpListener,
    store: Arc<Mutex<Store>>,
    pairing: Arc<Mutex<PairingManager>>,
    /// Device id -> live stream clones, keyed by session conn_id so a
    /// finished session removes exactly its own clone (no socket leak).
    active: Arc<Mutex<HashMap<String, Vec<(u64, Box<dyn TransportStream>)>>>>,
    confirm_handler: Mutex<Option<ConfirmHandler>>,
    handshake_timeout: Mutex<Duration>,
    xx_confirm_timeout: Mutex<Duration>,
    pending: Arc<AtomicUsize>,
}

impl DesktopServer {
    pub fn bind(addr: &str, store: Store) -> Result<Self> {
        let listener = TcpListener::bind(addr)?;
        Ok(Self {
            listener,
            store: Arc::new(Mutex::new(store)),
            pairing: Arc::new(Mutex::new(PairingManager::new())),
            active: Arc::new(Mutex::new(HashMap::new())),
            confirm_handler: Mutex::new(None),
            handshake_timeout: Mutex::new(DEFAULT_HANDSHAKE_TIMEOUT),
            xx_confirm_timeout: Mutex::new(DEFAULT_XX_CONFIRM_TIMEOUT),
            pending: Arc::new(AtomicUsize::new(0)),
        })
    }

    pub fn local_addr(&self) -> Result<SocketAddr> {
        Ok(self.listener.local_addr()?)
    }

    /// Install the pairing confirmation hook. Without one, pairing is auto-
    /// accepted (tests/tooling); the desktop app always installs a UI
    /// confirmation.
    pub fn set_confirm_handler(&self, handler: ConfirmHandler) {
        *self.confirm_handler.lock().unwrap() = Some(handler);
    }

    pub fn set_handshake_timeout(&self, timeout: Duration) {
        *self.handshake_timeout.lock().unwrap() = timeout;
    }

    /// How long XX message 3 may take (the phone-side fingerprint
    /// confirmation).
    pub fn set_xx_confirm_timeout(&self, timeout: Duration) {
        *self.xx_confirm_timeout.lock().unwrap() = timeout;
    }

    /// Start a pairing offer and return the QR payload to display.
    pub fn start_pairing(&self, host: &str) -> QrPayload {
        self.start_pairing_at(host, now_ms())
    }

    pub fn start_pairing_at(&self, host: &str, now: i64) -> QrPayload {
        let (token, code) = self.pairing.lock().unwrap().start_offer(now);
        let store = self.store.lock().unwrap();
        QrPayload {
            v: 1,
            host: host.to_string(),
            port: self.listener.local_addr().map(|a| a.port()).unwrap_or(0),
            token,
            code,
            pc_name: store.pc_name.clone(),
            pc_pubkey_b64: store.identity.public_key_b64(),
            fingerprint: fingerprint_hex(&store.identity.public_key),
        }
    }

    pub fn current_code(&self) -> Option<String> {
        self.pairing.lock().unwrap().current_code(now_ms())
    }

    pub fn pairing_expires_at_ms(&self) -> Option<i64> {
        self.pairing.lock().unwrap().offer_expires_at_ms(now_ms())
    }

    pub fn pairing_locked(&self) -> bool {
        self.pairing.lock().unwrap().is_locked(now_ms())
    }

    /// When the pairing lock lifts (None when not locked), so the pairing
    /// screen can show the locked state instead of a dead QR.
    pub fn pairing_locked_until_ms(&self) -> Option<i64> {
        self.pairing.lock().unwrap().locked_until_ms(now_ms())
    }

    pub fn pc_fingerprint_short(&self) -> String {
        fingerprint_short(&self.store.lock().unwrap().identity.public_key)
    }

    pub fn devices(&self) -> Vec<PairedDevice> {
        self.store.lock().unwrap().devices.clone()
    }

    /// Device ids with a live session right now (real connection state).
    pub fn connected_device_ids(&self) -> Vec<String> {
        self.active
            .lock()
            .unwrap()
            .iter()
            .filter(|(_, streams)| !streams.is_empty())
            .map(|(id, _)| id.clone())
            .collect()
    }

    pub fn active_session_count(&self) -> usize {
        self.active.lock().unwrap().values().map(|v| v.len()).sum()
    }

    pub fn settings(&self) -> Settings {
        self.store.lock().unwrap().settings.clone()
    }

    /// Merge a settings_sync snapshot from the phone, persist, return merged.
    pub fn merge_remote_settings(&self, remote: &Settings) -> Result<Settings> {
        let mut store = self.store.lock().unwrap();
        store.settings.merge_remote(remote);
        store.save()?;
        Ok(store.settings.clone())
    }

    pub fn update_settings(&self, settings: Settings) -> Result<()> {
        let mut store = self.store.lock().unwrap();
        store.settings = settings;
        store.settings.sanitize();
        store.save()
    }

    /// Per-device feature on/off. Persists and returns the new value.
    pub fn set_device_feature(
        &self,
        device_id: &str,
        feature: &str,
        on: bool,
    ) -> Result<Option<bool>> {
        let mut store = self.store.lock().unwrap();
        let Some(device) = store.devices.iter_mut().find(|d| d.id == device_id) else {
            return Ok(None);
        };
        match feature {
            "keyboard" => device.features.keyboard = on,
            "microphone" => device.features.microphone = on,
            "webcam" => device.features.webcam = on,
            _ => return Ok(None),
        }
        store.save()?;
        Ok(Some(on))
    }

    pub fn device_feature(&self, device_id: &str, feature: &str) -> bool {
        self.store
            .lock()
            .unwrap()
            .devices
            .iter()
            .find(|d| d.id == device_id)
            .map(|d| match feature {
                "keyboard" => d.features.keyboard,
                "microphone" => d.features.microphone,
                "webcam" => d.features.webcam,
                _ => false,
            })
            .unwrap_or(false)
    }

    /// Per-app keyboard rules (exe name lowercase -> allowed).
    pub fn keyboard_app_rules(&self) -> std::collections::HashMap<String, bool> {
        self.store.lock().unwrap().keyboard_app_rules.clone()
    }

    pub fn set_keyboard_app_rule(&self, exe_name: &str, allowed: Option<bool>) -> Result<()> {
        let mut store = self.store.lock().unwrap();
        match allowed {
            Some(value) => {
                store
                    .keyboard_app_rules
                    .insert(exe_name.to_lowercase(), value);
            }
            None => {
                store.keyboard_app_rules.remove(&exe_name.to_lowercase());
            }
        }
        store.save()
    }

    /// Revoke a device: future reconnects are rejected and any live session
    /// for it is dropped immediately.
    pub fn revoke(&self, device_id: &str) -> Result<bool> {
        let revoked = {
            let mut store = self.store.lock().unwrap();
            let r = store.revoke(device_id);
            if r {
                store.save()?;
            }
            r
        };
        if let Some(streams) = self.active.lock().unwrap().remove(device_id) {
            for (_, s) in streams {
                s.shutdown();
            }
        }
        Ok(revoked)
    }

    /// Permanently forget a revoked device (cleanup path in the desktop
    /// Devices screen).
    pub fn delete_device(&self, device_id: &str) -> Result<bool> {
        let deleted = {
            let mut store = self.store.lock().unwrap();
            let d = store.delete_device(device_id);
            if d {
                store.save()?;
            }
            d
        };
        if deleted {
            if let Some(streams) = self.active.lock().unwrap().remove(device_id) {
                for (_, s) in streams {
                    s.shutdown();
                }
            }
        }
        Ok(deleted)
    }

    /// Accept one raw TCP connection. The desktop accept loop spawns a thread
    /// per connection and calls [`DesktopServer::handle_connection`] there,
    /// so one silent peer cannot block everyone else.
    pub fn accept_raw(&self) -> Result<TcpStream> {
        let (stream, _peer) = self.listener.accept()?;
        let _ = stream.set_nodelay(true);
        Ok(stream)
    }

    /// Accept and authenticate one connection (single-threaded convenience
    /// for tests; the desktop uses accept_raw + a thread per connection).
    pub fn accept_one(&self) -> Result<Session> {
        let stream = self.accept_raw()?;
        self.handle_connection(stream)
    }

    /// Run the Noise handshake and authenticate one connection.
    pub fn handle_connection(&self, stream: TcpStream) -> Result<Session> {
        self.handle_stream(Box::new(stream), StreamKind::Tcp)
    }

    /// Authenticate one connection over any transport (TCP Wi-Fi/USB,
    /// Bluetooth RFCOMM).
    pub fn handle_stream(
        &self,
        mut stream: Box<dyn TransportStream>,
        kind: StreamKind,
    ) -> Result<Session> {
        if self.pending.fetch_add(1, Ordering::SeqCst) >= MAX_PENDING_HANDSHAKES {
            self.pending.fetch_sub(1, Ordering::SeqCst);
            stream.shutdown();
            return Err(CoreError::Invalid("too many pending handshakes".into()));
        }
        let result = self.authenticate(&mut *stream, kind);
        self.pending.fetch_sub(1, Ordering::SeqCst);
        result
    }

    fn authenticate(&self, stream: &mut dyn TransportStream, kind: StreamKind) -> Result<Session> {
        let timeout = *self.handshake_timeout.lock().unwrap();
        let xx_timeout = *self.xx_confirm_timeout.lock().unwrap();
        let peer_ip = stream.peer_ip();
        let _ = stream.set_read_timeout(Some(timeout));
        let _ = stream.set_write_timeout(Some(timeout));
        let (identity, pc_name, pc_pubkey_b64) = {
            let store = self.store.lock().unwrap();
            (
                store.identity.clone(),
                store.pc_name.clone(),
                store.identity.public_key_b64(),
            )
        };
        // XX msg3 gets the human-confirm window; the base timeout is restored
        // inside before the first transport message is read.
        let hs = responder_handshake_timed(stream, &identity, Some(timeout), Some(xx_timeout))?;
        let pattern = hs.pattern;
        let remote_static = hs.remote_static.clone();
        let session_stream = stream.try_clone_box()?;
        let mut session = Session::new(session_stream, hs.transport, remote_static.clone())?;

        // First transport message must be pair_request on every path.
        let request: PairRequestPayload = match session.recv() {
            Ok(env) if env.msg_type == MessageType::PairRequest => match env.payload_as() {
                Ok(request) => request,
                Err(e) => {
                    self.reject(&mut session, &pc_name, &pc_pubkey_b64, "bad pair_request");
                    return Err(e);
                }
            },
            Ok(_) => {
                self.reject(&mut session, &pc_name, &pc_pubkey_b64, "pairing required");
                return Err(CoreError::NotPaired);
            }
            Err(e) => return Err(e),
        };

        // Phone_id is required on every path: an empty claim is malformed,
        // and letting it through would share one identity slot between every
        // broken client.
        if request.phone_id.trim().is_empty() {
            let e = CoreError::PairingRejected("empty phone_id".into());
            self.reject(&mut session, &pc_name, &pc_pubkey_b64, &e.to_string());
            return Err(e);
        }

        // Label for the pill: Bluetooth from the socket, USB from a detected
        // tethering subnet or the user's explicit USB claim, otherwise Wi-Fi
        // (see transport::classify).
        let transport_kind = classify(kind, peer_ip, request.transport.as_deref());

        let has_credential = request.token.is_some() || request.code.is_some();
        let device: PairedDevice = if has_credential {
            // 1) Credential must be valid (wrong guesses count, not
            // consumed).
            let checked = match self.pairing.lock().unwrap().check(
                request.token.as_deref(),
                request.code.as_deref(),
                now_ms(),
            ) {
                Ok(checked) => checked,
                Err(e) => {
                    self.reject(&mut session, &pc_name, &pc_pubkey_b64, &e.to_string());
                    return Err(e);
                }
            };
            // 2) One phone_id may not pair two different keys.
            if self
                .store
                .lock()
                .unwrap()
                .phone_id_conflict(&remote_static, Some(&request.phone_id))
            {
                let e = CoreError::PairingRejected(
                    "phone_id already paired with a different key".into(),
                );
                self.reject(&mut session, &pc_name, &pc_pubkey_b64, &e.to_string());
                return Err(e);
            }
            // 3) User confirmation on the desktop. A rejection here does not
            // consume the offer.
            let handler = self.confirm_handler.lock().unwrap().clone();
            if let Some(handler) = handler {
                let confirm = PairingConfirm {
                    phone_name: request.phone_name.clone(),
                    phone_id: request.phone_id.clone(),
                    phone_fingerprint_short: fingerprint_short(&remote_static),
                    pc_fingerprint_short: fingerprint_short(&identity.public_key),
                    pattern: match pattern {
                        Pattern::Ik => "ik",
                        Pattern::Xx => "xx",
                    },
                };
                if !handler(&confirm) {
                    let e = CoreError::PairingRejected("rejected on PC".into());
                    self.reject(&mut session, &pc_name, &pc_pubkey_b64, &e.to_string());
                    return Err(e);
                }
            }
            // 4) Only now consume the one-time offer and store the device,
            // atomically under the store lock: re-check the phone_id conflict
            // (another connection may have paired during the confirmation).
            let mut store = self.store.lock().unwrap();
            if store.phone_id_conflict(&remote_static, Some(&request.phone_id)) {
                drop(store);
                let e = CoreError::PairingRejected(
                    "phone_id already paired with a different key".into(),
                );
                self.reject(&mut session, &pc_name, &pc_pubkey_b64, &e.to_string());
                return Err(e);
            }
            if !self.pairing.lock().unwrap().consume(checked, now_ms()) {
                drop(store);
                let e = CoreError::PairingExpired;
                self.reject(&mut session, &pc_name, &pc_pubkey_b64, &e.to_string());
                return Err(e);
            }
            let d = store.upsert_paired_device(
                &request.phone_name,
                &remote_static,
                Some(&request.phone_id),
            )?;
            store.touch_connected(&remote_static, transport_kind);
            store.save()?;
            d
        } else {
            // Reconnect: only a known, non-revoked static key is accepted.
            let mut store = self.store.lock().unwrap();
            if store.is_known_active(&remote_static) {
                store.touch_connected(&remote_static, transport_kind);
                let d = store.find_by_pubkey(&remote_static).unwrap().clone();
                store.save()?;
                d
            } else {
                drop(store);
                self.reject(&mut session, &pc_name, &pc_pubkey_b64, "not paired");
                return Err(CoreError::NotPaired);
            }
        };

        session.peer_name = device.name.clone();
        session.peer_id = Some(device.id.clone());
        session.transport_kind = transport_kind;
        session.send_payload(
            MessageType::PairResult,
            &PairResultPayload {
                ok: true,
                pc_name,
                pc_pubkey_b64,
                error: None,
            },
        )?;
        // Authenticated: the handshake timeout no longer applies.
        let _ = stream.set_read_timeout(None);
        let _ = stream.set_write_timeout(None);
        let _ = session.set_read_timeout(None);
        if let Ok(clone) = session.stream_clone() {
            self.active
                .lock()
                .unwrap()
                .entry(device.id.clone())
                .or_default()
                .push((session.conn_id, clone));
        }
        let active = self.active.clone();
        let device_id = device.id;
        session.set_on_close(Arc::new(move |conn_id| {
            let mut active = active.lock().unwrap();
            if let Some(streams) = active.get_mut(&device_id) {
                streams.retain(|(id, _)| *id != conn_id);
                if streams.is_empty() {
                    active.remove(&device_id);
                }
            }
        }));
        Ok(session)
    }

    fn reject(&self, session: &mut Session, pc_name: &str, pc_pubkey_b64: &str, why: &str) {
        let _ = session.send_payload(
            MessageType::PairResult,
            &PairResultPayload {
                ok: false,
                pc_name: pc_name.to_string(),
                pc_pubkey_b64: pc_pubkey_b64.to_string(),
                error: Some(why.to_string()),
            },
        );
        session.close();
    }
}
