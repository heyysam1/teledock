//! Regression tests for the.

use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tele_dock_core::noise::{initiator_handshake, Pattern};
use tele_dock_core::protocol::{now_ms, read_frame, write_frame, MessageType, PingPayload};
use tele_dock_core::settings::{Language, Settings, Theme};
use tele_dock_core::storage::Identity;
use tele_dock_core::{DesktopServer, PhoneClient, Session, Store};

fn temp_store(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "tele-dock-regression-{}-{}",
        std::process::id(),
        tag
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir.join("store.json")
}

fn make_server(tag: &str) -> (Arc<DesktopServer>, std::net::SocketAddr) {
    let store = Store::load(&temp_store(tag), "Test-PC").unwrap();
    let server = Arc::new(DesktopServer::bind("127.0.0.1:0", store).unwrap());
    let addr = server.local_addr().unwrap();
    (server, addr)
}

fn accept_async(
    server: &Arc<DesktopServer>,
) -> std::thread::JoinHandle<tele_dock_core::Result<Session>> {
    let server = server.clone();
    std::thread::spawn(move || server.accept_one())
}

/// Capture a real IK handshake message 1 by playing responder badly: connect,
/// send msg1 (pattern byte + frame), read msg2, then drop.
fn capture_msg1(qr: &tele_dock_core::QrPayload) -> Vec<u8> {
    // Recording listener: take the first frame a real client sends, then hang
    // up.
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let proxy_addr = listener.local_addr().unwrap();
    let captured = Arc::new(std::sync::Mutex::new(Vec::new()));
    let captured2 = captured.clone();
    std::thread::spawn(move || {
        let (mut client_side, _) = listener.accept().unwrap();
        let frame = read_frame(&mut client_side).unwrap().unwrap();
        *captured2.lock().unwrap() = frame;
        let _ = client_side.shutdown(std::net::Shutdown::Both);
    });
    let phone = PhoneClient::new("Capture Phone").unwrap();
    let mut qr_via_proxy = qr.clone();
    qr_via_proxy.host = "127.0.0.1".into();
    qr_via_proxy.port = proxy_addr.port();
    let _ = phone.pair_with_qr(&qr_via_proxy); // fails: no msg2 ever comes
    let frame = captured.lock().unwrap().clone();
    assert!(!frame.is_empty(), "msg1 captured");
    assert_eq!(frame[0], Pattern::Ik.wire_byte());
    frame
}

#[test]
fn replayed_handshake_frame_creates_no_device_and_token_survives() {
    let (server, addr) = make_server("replay");
    server.set_handshake_timeout(Duration::from_millis(600));
    let qr = server.start_pairing("127.0.0.1");
    let frame = capture_msg1(&qr);

    // Attacker replays the captured msg1. The handshake completes on the
    // server side, but the attacker cannot encrypt the first transport
    // message, so nothing is consumed or stored.
    let accept = accept_async(&server);
    let mut raw = TcpStream::connect(addr).unwrap();
    write_frame(&mut raw, &frame).unwrap();
    let _msg2 = read_frame(&mut raw).unwrap(); // server handshake reply
                                               // Attacker sends garbage as the "first
                                               // transport message".
    write_frame(&mut raw, b"not a valid transport message").unwrap();
    assert!(accept.join().unwrap().is_err(), "replay must be rejected");
    assert!(server.devices().is_empty(), "replay created a device!");

    // The real phone can still pair with the same offer afterwards.
    let phone = PhoneClient::new("Real Phone").unwrap();
    let accept = accept_async(&server);
    let _client = phone.pair_with_qr(&qr).expect("real phone still pairs");
    let _desktop = accept.join().unwrap().expect("server accepts real phone");
    assert_eq!(server.devices().len(), 1);
}

#[test]
fn silent_connection_times_out_and_does_not_block_pairing() {
    let (server, addr) = make_server("silent");
    server.set_handshake_timeout(Duration::from_millis(500));
    let qr = server.start_pairing("127.0.0.1");

    // A connection that never sends anything, handled on its own thread
    // exactly like the desktop accept loop does.
    let silent_server = server.clone();
    let silent = std::thread::spawn(move || {
        let stream = silent_server.accept_raw().unwrap();
        silent_server.handle_connection(stream)
    });
    let _raw = TcpStream::connect(addr).unwrap(); // says nothing

    // Meanwhile a real phone pairs on another connection.
    let phone = PhoneClient::new("Real Phone").unwrap();
    let accept = accept_async(&server);
    let _client = phone.pair_with_qr(&qr).expect("pairing not blocked");
    let _desktop = accept.join().unwrap().unwrap();

    // The silent connection is dropped by the handshake timeout.
    assert!(silent.join().unwrap().is_err());
}

#[test]
fn confirm_rejection_does_not_consume_token() {
    let (server, _addr) = make_server("confirm");
    let qr = server.start_pairing("127.0.0.1");
    server.set_confirm_handler(Arc::new(|confirm| {
        assert_eq!(confirm.phone_name, "Confirm Phone");
        assert_eq!(confirm.pattern, "ik");
        false // user taps Reject
    }));
    let phone = PhoneClient::new("Confirm Phone").unwrap();
    let accept = accept_async(&server);
    assert!(phone.pair_with_qr(&qr).is_err());
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());

    // Same offer still works once the user accepts.
    server.set_confirm_handler(Arc::new(|_| true));
    let accept = accept_async(&server);
    let _client = phone.pair_with_qr(&qr).expect("token survived rejection");
    let _desktop = accept.join().unwrap().unwrap();
    assert_eq!(server.devices().len(), 1);
}

#[test]
fn session_end_removes_active_socket_and_client_sees_eof() {
    let (server, _addr) = make_server("leak");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Leak Phone").unwrap();
    let accept = accept_async(&server);
    let mut client = phone.pair_with_qr(&qr).unwrap();
    let desktop = accept.join().unwrap().unwrap();
    assert_eq!(server.active_session_count(), 1);
    assert_eq!(server.connected_device_ids().len(), 1);

    drop(desktop);
    assert_eq!(server.active_session_count(), 0, "active map leaked");
    assert!(server.connected_device_ids().is_empty());

    client
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    assert!(
        client.recv().is_err(),
        "client must see EOF after session end"
    );
}

#[test]
fn same_phone_id_with_different_key_is_rejected() {
    let (server, _addr) = make_server("phoneid");
    let qr = server.start_pairing("127.0.0.1");
    let phone_a = PhoneClient::new("Phone A").unwrap();
    let accept = accept_async(&server);
    let _a = phone_a.pair_with_qr(&qr).unwrap();
    let _d = accept.join().unwrap().unwrap();
    let device_a = server.devices()[0].clone();
    assert_ne!(device_a.id, phone_a.phone_id, "id must be server-generated");
    assert_eq!(
        device_a.phone_id.as_deref(),
        Some(phone_a.phone_id.as_str())
    );

    // A different key claiming the same phone_id must not pair, and revoking
    // device A must not affect anything else.
    let qr2 = server.start_pairing("127.0.0.1");
    let impostor =
        PhoneClient::with_identity(Identity::generate().unwrap(), "Impostor", &phone_a.phone_id);
    let accept = accept_async(&server);
    assert!(impostor.pair_with_qr(&qr2).is_err());
    assert!(accept.join().unwrap().is_err());
    assert_eq!(server.devices().len(), 1);
    assert!(server.revoke(&device_a.id).unwrap());
    assert!(server.devices()[0].revoked);
}

#[test]
fn settings_future_clamp_and_device_only_stamp() {
    let now = now_ms();
    // Remote clock far in the future: clamped to now, does not win forever.
    let mut local = Settings {
        updated_at: now,
        shared_updated_at: Some(now),
        theme: Theme::Dark,
        ..Default::default()
    };
    let remote = Settings {
        updated_at: now + 10 * 365 * 24 * 3600 * 1000,
        shared_updated_at: Some(now + 10 * 365 * 24 * 3600 * 1000),
        theme: Theme::Light,
        ..Default::default()
    };
    local.merge_remote_at(&remote, now);
    assert_eq!(
        local.effective_shared_updated_at(),
        now,
        "future stamp clamped"
    );
    // A later honest change still wins for shared fields, but theme is
    // device-only and never follows the remote.
    let later = Settings {
        updated_at: now + 1000,
        shared_updated_at: Some(now + 1000),
        theme: Theme::Light,
        language: Language::Bn,
        ..Default::default()
    };
    assert!(local.merge_remote_at(&later, now + 1000));
    assert_eq!(local.language, Language::Bn);
    assert_eq!(local.theme, Theme::Dark);

    // Device-only change does not bump the shared stamp.
    let mut s = Settings::default();
    s.touch_shared(100);
    s.start_with_windows = true;
    s.touch_device(200);
    assert_eq!(s.updated_at, 200);
    assert_eq!(s.effective_shared_updated_at(), 100);
}

#[test]
fn corrupt_private_key_recovers_and_backup_has_no_key() {
    let path = temp_store("corruptkey");
    let store = Store::load(&path, "Test-PC").unwrap();
    let old_pub = store.identity.public_key.clone();
    drop(store);
    // Corrupt the stored private key but keep valid JSON.
    let raw = std::fs::read_to_string(&path).unwrap();
    let marker = "\"pc_private_key_b64\": \"";
    let start = raw.find(marker).unwrap() + marker.len();
    let end = raw[start..].find('"').unwrap() + start;
    let secret = raw[start..end].to_string();
    let corrupted = format!("{}!!!not-base64!!!{}", &raw[..start], &raw[end..]);
    std::fs::write(&path, corrupted).unwrap();

    let recovered = Store::load(&path, "Test-PC").expect("must not hard-fail");
    assert_ne!(
        recovered.identity.public_key, old_pub,
        "identity regenerated"
    );
    let backup = recovered.recovered_backup.clone().expect("backup kept");
    let backup_text = std::fs::read_to_string(&backup).unwrap();
    assert!(
        !backup_text.contains(&secret),
        "backup must not contain the key"
    );
    assert!(backup_text.contains("\"pc_private_key_b64\": \"\""));
    // Reloading works and keeps the recovered identity.
    let reloaded = Store::load(&path, "Test-PC").unwrap();
    assert_eq!(reloaded.identity.public_key, recovered.identity.public_key);
    assert!(reloaded.recovered_backup.is_none());
}

#[cfg(unix)]
#[test]
fn store_file_permissions_are_owner_only() {
    use std::os::unix::fs::PermissionsExt;
    let path = temp_store("perms");
    let _store = Store::load(&path, "Test-PC").unwrap();
    let mode = std::fs::metadata(&path).unwrap().permissions().mode() & 0o777;
    assert_eq!(mode, 0o600);
}

#[test]
fn ping_payload_canonical_field() {
    let payload = PingPayload { sent_at_ms: 7 };
    let json = serde_json::to_string(&payload).unwrap();
    assert!(json.contains("\"sent_at_ms\":7"), "got {json}");
    // First transport message type is pair_request even for reconnect:
    // covered by flow tests; here just pin the message type name.
    assert_eq!(
        serde_json::to_string(&MessageType::PairRequest).unwrap(),
        "\"pair_request\""
    );
    let _ = initiator_handshake; // keep import used in all cfgs
    let mut sink = Vec::new();
    sink.write_all(b"").unwrap();
    let mut empty: &[u8] = b"";
    assert_eq!(empty.read(&mut [0u8; 1]).unwrap(), 0);
}

// Regressions

#[test]
fn xx_slow_human_confirm_outlives_handshake_timeout() {
    // Production values: 10s handshake, 60s for the XX fingerprint tap.
    assert_eq!(
        tele_dock_core::DEFAULT_HANDSHAKE_TIMEOUT,
        Duration::from_secs(10)
    );
    assert_eq!(
        tele_dock_core::DEFAULT_XX_CONFIRM_TIMEOUT,
        Duration::from_secs(60)
    );

    let (server, addr) = make_server("xxslow");
    server.set_handshake_timeout(Duration::from_millis(300));
    server.set_xx_confirm_timeout(Duration::from_secs(5));
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Slow Confirm Phone").unwrap();
    let accept = accept_async(&server);
    // The human takes 900ms to compare fingerprints: far beyond the 300ms
    // handshake timeout, well inside the XX confirm window.
    let client = phone
        .pair_with_code_confirm(addr, &qr.code, &|_pc_key| {
            std::thread::sleep(Duration::from_millis(900));
            true
        })
        .expect("slow XX confirm must still pair");
    let _desktop = accept.join().unwrap().expect("server accepts");
    assert_eq!(server.devices().len(), 1);
    drop(client);
}

#[test]
fn xx_confirm_past_deadline_fails_and_code_survives() {
    let (server, addr) = make_server("xxlate");
    server.set_handshake_timeout(Duration::from_millis(300));
    server.set_xx_confirm_timeout(Duration::from_millis(400));
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Late Confirm Phone").unwrap();
    let accept = accept_async(&server);
    let result = phone.pair_with_code_confirm(addr, &qr.code, &|_pc_key| {
        std::thread::sleep(Duration::from_millis(900));
        true
    });
    assert!(result.is_err(), "confirm after the deadline must fail");
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());

    // Nothing was checked or consumed, so the same code still pairs.
    server.set_xx_confirm_timeout(Duration::from_secs(5));
    let accept = accept_async(&server);
    let _client = phone
        .pair_with_code(addr, &qr.code)
        .expect("code survives a late confirm");
    let _desktop = accept.join().unwrap().unwrap();
    assert_eq!(server.devices().len(), 1);
}

#[test]
fn offer_refresh_during_confirm_burns_neither_old_nor_new() {
    let (server, _addr) = make_server("refreshrace");
    let qr_old = server.start_pairing("127.0.0.1");
    // While the desktop confirmation is pending, the pairing screen refreshes
    // the offer (expiry countdown hit zero).
    let refreshed = Arc::new(std::sync::Mutex::new(None));
    let refreshed2 = refreshed.clone();
    let server2 = server.clone();
    server.set_confirm_handler(Arc::new(move |_confirm| {
        *refreshed2.lock().unwrap() = Some(server2.start_pairing("127.0.0.1"));
        true // user accepts, but for the OLD offer
    }));
    let phone = PhoneClient::new("Race Phone").unwrap();
    let accept = accept_async(&server);
    assert!(
        phone.pair_with_qr(&qr_old).is_err(),
        "old credential must not pair after refresh"
    );
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());

    // The fresh QR was not burned by the stale consume.
    server.set_confirm_handler(Arc::new(|_| true));
    let qr_new = refreshed.lock().unwrap().clone().expect("offer refreshed");
    assert_ne!(qr_new.token, qr_old.token);
    let accept = accept_async(&server);
    let _client = phone.pair_with_qr(&qr_new).expect("fresh QR still pairs");
    let _desktop = accept.join().unwrap().unwrap();
    assert_eq!(server.devices().len(), 1);
}

#[test]
fn revoked_phone_id_repairs_with_new_key_and_revoked_record_deletes() {
    let (server, _addr) = make_server("revokedrepair");
    let qr = server.start_pairing("127.0.0.1");
    let phone_a = PhoneClient::new("Phone A").unwrap();
    let accept = accept_async(&server);
    let _a = phone_a.pair_with_qr(&qr).unwrap();
    let _d = accept.join().unwrap().unwrap();
    let device_a = server.devices()[0].clone();

    // Active device cannot be deleted; revoke first.
    assert!(!server.delete_device(&device_a.id).unwrap());
    assert!(server.revoke(&device_a.id).unwrap());

    // The phone regenerated its key (corrupt-key recovery) but kept its
    // phone_id: re-pairing must work now that the old record is revoked.
    let phone_b =
        PhoneClient::with_identity(Identity::generate().unwrap(), "Phone A", &phone_a.phone_id);
    let qr2 = server.start_pairing("127.0.0.1");
    let accept = accept_async(&server);
    let _b = phone_b
        .pair_with_qr(&qr2)
        .expect("revoked record must not deadlock re-pairing");
    let _d = accept.join().unwrap().unwrap();
    assert_eq!(server.devices().len(), 2);

    // Cleanup path: the stale revoked record deletes, the active stays.
    assert!(server.delete_device(&device_a.id).unwrap());
    assert_eq!(server.devices().len(), 1);
    assert!(!server.devices()[0].revoked);
}

#[test]
fn empty_phone_id_rejected_without_burning_offer() {
    let (server, _addr) = make_server("emptyphoneid");
    let qr = server.start_pairing("127.0.0.1");
    let broken = PhoneClient::with_identity(Identity::generate().unwrap(), "Broken", "");
    let accept = accept_async(&server);
    assert!(broken.pair_with_qr(&qr).is_err());
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());

    let phone = PhoneClient::new("Real Phone").unwrap();
    let accept = accept_async(&server);
    let _client = phone
        .pair_with_qr(&qr)
        .expect("offer survives an empty phone_id rejection");
    let _desktop = accept.join().unwrap().unwrap();
    assert_eq!(server.devices().len(), 1);
}
