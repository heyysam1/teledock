//! End-to-end loopback tests with a mock phone (PhoneClient) against the
//! desktop server.

use std::io::Write;
use std::net::TcpStream;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tele_dock_core::protocol::{
    Envelope, HelloPayload, MessageType, PingPayload, MAX_MESSAGE_BYTES,
};
use tele_dock_core::settings::{Language, Settings, Theme, UpdatedBy};
use tele_dock_core::{DesktopServer, PhoneClient, Session, Store};

fn temp_store(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("tele-dock-flow-{}-{}", std::process::id(), tag));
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

/// Run accept_one on a thread; returns a handle yielding the server session.
fn accept_async(
    server: &Arc<DesktopServer>,
) -> std::thread::JoinHandle<tele_dock_core::Result<Session>> {
    let server = server.clone();
    std::thread::spawn(move || server.accept_one())
}

#[test]
fn full_flow_pair_hello_ping_pong_settings_sync() {
    let (server, _addr) = make_server("full");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Mock Phone").unwrap();

    let accept = accept_async(&server);
    let mut client = phone.pair_with_qr(&qr).expect("pairing succeeds");
    let mut desktop = accept.join().unwrap().expect("server accepts");
    assert_eq!(desktop.peer_name, "Mock Phone");
    assert_eq!(client.peer_name, "Test-PC");
    assert_eq!(server.devices().len(), 1);

    // Hello both ways
    client
        .send_payload(
            MessageType::Hello,
            &HelloPayload {
                device_name: "Mock Phone".into(),
                app_version: "0.1.0".into(),
                protocol_version: 1,
                features: Default::default(),
            },
        )
        .unwrap();
    let hello = desktop.recv().unwrap();
    assert_eq!(hello.msg_type, MessageType::Hello);
    desktop
        .send_payload(
            MessageType::Hello,
            &HelloPayload {
                device_name: "Test-PC".into(),
                app_version: "0.1.0".into(),
                protocol_version: 1,
                features: Default::default(),
            },
        )
        .unwrap();
    assert_eq!(client.recv().unwrap().msg_type, MessageType::Hello);

    // Ping -> pong
    client
        .send_payload(MessageType::Ping, &PingPayload { sent_at_ms: 4242 })
        .unwrap();
    let ping = desktop.recv().unwrap();
    assert_eq!(ping.msg_type, MessageType::Ping);
    let ping_payload: PingPayload = ping.payload_as().unwrap();
    desktop
        .send_payload(
            MessageType::Pong,
            &PingPayload {
                sent_at_ms: ping_payload.sent_at_ms,
            },
        )
        .unwrap();
    let pong = client.recv().unwrap();
    assert_eq!(pong.msg_type, MessageType::Pong);
    assert_eq!(pong.payload_as::<PingPayload>().unwrap().sent_at_ms, 4242);

    // Settings_sync: phone changes shared fields, tries to flip a device-only
    // desktop field; merge must keep desktop's value.
    let phone_settings = Settings {
        updated_at: tele_dock_core::protocol::now_ms(),
        shared_updated_at: Some(tele_dock_core::protocol::now_ms()),
        updated_by: UpdatedBy::Android,
        theme: Theme::Light,
        language: Language::Bn,
        start_with_windows: true, // device-only on desktop, must not stick
        haptic_feedback: false,
        ..Default::default()
    };
    client
        .send_payload(MessageType::SettingsSync, &phone_settings)
        .unwrap();
    let sync = desktop.recv().unwrap();
    assert_eq!(sync.msg_type, MessageType::SettingsSync);
    let remote: Settings = sync.payload_as().unwrap();
    let merged = server.merge_remote_settings(&remote).unwrap();
    // Theme is device-only: phone going light must not flip the desktop.
    assert_eq!(merged.theme, Theme::Dark);
    assert_eq!(merged.language, Language::Bn);
    assert!(!merged.start_with_windows, "device-only field overwritten!");
    desktop
        .send_payload(MessageType::SettingsSync, &merged)
        .unwrap();

    // Phone merges the reply: its own haptic_feedback must survive.
    let reply = client.recv().unwrap();
    let mut local = phone_settings.clone();
    local.merge_remote(&reply.payload_as::<Settings>().unwrap());
    assert!(
        !local.haptic_feedback,
        "phone device-only field overwritten!"
    );
    assert_eq!(
        local.theme,
        Theme::Light,
        "phone theme overwritten by desktop reply!"
    );
}

#[test]
fn code_only_pairing_then_ik_reconnect() {
    let (server, addr) = make_server("code");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Code Phone").unwrap();

    let accept = accept_async(&server);
    let client = phone.pair_with_code(addr, &qr.code).expect("code pairing");
    let _desktop = accept.join().unwrap().unwrap();
    let pc_pubkey = client.remote_static.clone();
    drop(client);
    drop(_desktop);

    // Reconnect with learned PC key, no credential.
    let accept = accept_async(&server);
    let _client2 = phone.reconnect(addr, &pc_pubkey).expect("reconnect");
    let _desktop2 = accept.join().unwrap().unwrap();
}

#[test]
fn wrong_code_rejected_and_unpaired_data_refused() {
    let (server, addr) = make_server("wrong");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Stranger").unwrap();
    let wrong = if qr.code == "000000" {
        "111111"
    } else {
        "000000"
    };

    let accept = accept_async(&server);
    let err = phone.pair_with_code(addr, wrong).err().expect("must fail");
    assert!(err.to_string().contains("wrong"), "got: {err}");
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());

    // A never-paired phone trying to reconnect (no credential) is refused: no
    // data channel without pairing.
    let pc_pubkey = qr.pc_pubkey().unwrap();
    let accept = accept_async(&server);
    assert!(phone.reconnect(addr, &pc_pubkey).is_err());
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());
}

#[test]
fn expired_token_rejected() {
    let (server, _addr) = make_server("expired");
    // Offer created 6 minutes ago: already past the 5-minute expiry.
    let past = tele_dock_core::protocol::now_ms() - 6 * 60 * 1000;
    let qr = server.start_pairing_at("127.0.0.1", past);
    let phone = PhoneClient::new("Late Phone").unwrap();
    let accept = accept_async(&server);
    assert!(phone.pair_with_qr(&qr).is_err());
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());
}

#[test]
fn token_cannot_be_reused() {
    let (server, _addr) = make_server("reuse");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Phone A").unwrap();
    let accept = accept_async(&server);
    let _c = phone.pair_with_qr(&qr).unwrap();
    let _d = accept.join().unwrap().unwrap();

    let phone2 = PhoneClient::new("Phone B").unwrap();
    let accept = accept_async(&server);
    assert!(phone2.pair_with_qr(&qr).is_err(), "one-time token reused!");
    assert!(accept.join().unwrap().is_err());
    assert_eq!(server.devices().len(), 1);
}

#[test]
fn revoke_drops_session_and_blocks_reconnect() {
    let (server, addr) = make_server("revoke");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Revoked Phone").unwrap();
    let accept = accept_async(&server);
    let client = phone.pair_with_qr(&qr).unwrap();
    let mut desktop = accept.join().unwrap().unwrap();
    let pc_pubkey = client.remote_static.clone();
    let device_id = server.devices()[0].id.clone();

    assert!(server.revoke(&device_id).unwrap());

    // Live session is dropped: desktop recv fails.
    desktop
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    assert!(desktop.recv().is_err(), "revoked session still alive");
    drop(client);
    drop(desktop);

    // Reconnect with the same key is refused.
    let accept = accept_async(&server);
    assert!(phone.reconnect(addr, &pc_pubkey).is_err());
    assert!(accept.join().unwrap().is_err());
}

#[test]
fn duplicate_seq_is_dropped_not_delivered_twice() {
    let (server, _addr) = make_server("dup");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Dup Phone").unwrap();
    let accept = accept_async(&server);
    let mut client = phone.pair_with_qr(&qr).unwrap();
    let mut desktop = accept.join().unwrap().unwrap();

    let env = Envelope::new(MessageType::Ping, 100, serde_json::json!({"sent_at_ms": 1}));
    client.send_envelope(&env).unwrap();
    client.send_envelope(&env).unwrap(); // exact duplicate
    client
        .send_envelope(&Envelope::new(
            MessageType::Ping,
            101,
            serde_json::json!({"sent_at_ms": 2}),
        ))
        .unwrap();

    assert_eq!(desktop.recv().unwrap().seq, 100);
    assert_eq!(desktop.recv().unwrap().seq, 101, "duplicate was delivered");
}

#[test]
fn oversize_frame_closes_connection() {
    let (server, addr) = make_server("oversize");
    let accept = accept_async(&server);
    let mut raw = TcpStream::connect(addr).unwrap();
    // Announce a frame bigger than the 64KiB cap.
    raw.write_all(&((MAX_MESSAGE_BYTES as u32 + 1).to_be_bytes()))
        .unwrap();
    raw.write_all(b"x").unwrap();
    let result = accept.join().unwrap();
    assert!(result.is_err(), "oversize handshake frame accepted");
    // Server closed its side.
    raw.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    let mut buf = [0u8; 1];
    use std::io::Read;
    match raw.read(&mut buf) {
        Ok(0) => {} // EOF: closed
        Ok(n) => panic!("expected close, read {n} bytes"),
        Err(_) => {} // reset also counts as closed
    }
}

#[test]
fn plaintext_garbage_is_not_accepted() {
    let (server, addr) = make_server("garbage");
    let accept = accept_async(&server);
    let mut raw = TcpStream::connect(addr).unwrap();
    let junk = b"{\"v\":1,\"type\":\"ping\",\"seq\":1,\"ts\":0,\"payload\":{}}";
    raw.write_all(&(junk.len() as u32).to_be_bytes()).unwrap();
    raw.write_all(junk).unwrap();
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());
}

#[test]
fn rate_limit_closes_flooding_session() {
    let (server, _addr) = make_server("flood");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Flood Phone").unwrap();
    let accept = accept_async(&server);
    let mut client = phone.pair_with_qr(&qr).unwrap();
    let mut desktop = accept.join().unwrap().unwrap();

    for i in 0..250 {
        let _ = client.send_payload(MessageType::Ping, &PingPayload { sent_at_ms: i });
    }
    let mut received = 0;
    loop {
        match desktop.recv() {
            Ok(_) => received += 1,
            Err(e) => {
                assert!(
                    e.to_string().contains("rate"),
                    "expected rate limit, got {e} after {received}"
                );
                break;
            }
        }
        assert!(received <= 200, "more than 200 messages accepted in window");
    }
}
