//! (USB + Bluetooth transport) end-to-end: USB claim labelling over TCP, and
//! the full pairing + keyboard flow over an in-memory stream standing in for
//! Bluetooth RFCOMM (identical framing, Noise.

use std::path::PathBuf;
use std::sync::Arc;
use tele_dock_core::protocol::{AckPayload, EditPayload, MessageType};
use tele_dock_core::settings::ConnectionKind;
use tele_dock_core::transport::{memory_pair, StreamKind};
use tele_dock_core::{
    DesktopServer, KeyboardContext, KeyboardHub, KeyboardOutcome, KeyboardReceiver, MockInjector,
    PhoneClient, Session, Store,
};

fn temp_store(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("tele-dock-kb3-{}-{}", std::process::id(), tag));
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

fn pump_one(
    mut desktop: Session,
    receiver: &mut KeyboardReceiver<MockInjector>,
    ctx: &KeyboardContext,
) -> Session {
    let env = desktop.recv().expect("desktop recv");
    match receiver.handle(&env, ctx) {
        KeyboardOutcome::Applied { seq } => {
            desktop
                .send_payload(MessageType::Ack, &AckPayload { acked_seq: seq })
                .unwrap();
        }
        other => panic!("expected Applied, got {other:?}"),
    }
    desktop
}

fn expect_ack(client: &mut Session, seq: u64) {
    let env = client.recv().expect("ack recv");
    assert_eq!(env.msg_type, MessageType::Ack);
    let ack: AckPayload = env.payload_as().unwrap();
    assert_eq!(ack.acked_seq, seq);
}

#[test]
fn usb_over_adb_reverse_loopback_is_labelled_usb() {
    // adb reverse: the phone dials its own 127.0.0.1 and the desktop
    // sees a loopback peer. Loopback + the user's explicit USB claim is
    // the USB path now; no IP address was typed on either side. Pairing
    // (QR token here) still gates the session.
    let (server, addr) = make_server("usb");
    let qr = server.start_pairing("127.0.0.1");
    let mut phone = PhoneClient::new("Mock Phone").unwrap();
    phone.transport_claim = Some("usb".into());
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let _client = phone.pair_with_qr(&qr).unwrap();
    let desktop = accept.join().unwrap().unwrap();
    assert_eq!(desktop.transport_kind, ConnectionKind::Usb);
    let device = &server.devices()[0];
    assert_eq!(device.last_connection, Some(ConnectionKind::Usb));
    let _ = addr;
}

#[test]
fn bluetooth_like_stream_full_pairing_and_keyboard() {
    // In-memory duplex stands in for the RFCOMM stream: identical framing,
    // Noise XX, code verification, then keyboard + ack.
    let (server, _addr) = make_server("bt");
    let qr = server.start_pairing("127.0.0.1");
    let code = qr.code.clone();
    let (phone_end, pc_end) = memory_pair();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.handle_stream(pc_end, StreamKind::Bluetooth))
    };
    let mut phone = PhoneClient::new("Mock Phone").unwrap();
    phone.transport_claim = Some("bluetooth".into());
    let mut client = phone.pair_with_code_over(phone_end, &code).unwrap();
    let desktop = accept.join().unwrap().unwrap();
    assert_eq!(desktop.transport_kind, ConnectionKind::Bluetooth);
    let device_id = desktop.peer_id.clone().unwrap();
    assert_eq!(
        server.devices()[0].last_connection,
        Some(ConnectionKind::Bluetooth)
    );

    client
        .send_payload(
            MessageType::Edit,
            &EditPayload {
                backspaces: 0,
                text: "ব্লুটুথে লেখা".into(),
            },
        )
        .unwrap();
    let hub = KeyboardHub::new();
    hub.claim(&device_id).unwrap();
    let mut receiver = KeyboardReceiver::new(hub, MockInjector::new());
    let _desktop = pump_one(desktop, &mut receiver, &KeyboardContext::new(&device_id));
    expect_ack(&mut client, 2);
    assert_eq!(receiver.injector().field, "ব্লুটুথে লেখা");
}

#[test]
fn bluetooth_bond_alone_grants_nothing() {
    // An unpaired phone on a Bluetooth stream without the code is rejected
    // exactly like TCP: no credential, no session.
    let (server, _addr) = make_server("bt-reject");
    let (phone_end, pc_end) = memory_pair();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.handle_stream(pc_end, StreamKind::Bluetooth))
    };
    let phone = PhoneClient::new("Stranger").unwrap();
    // Wrong code (no pairing offer was even started with this code).
    let result = phone.pair_with_code_over(phone_end, "000000");
    assert!(result.is_err());
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());
}

#[test]
fn concurrent_writers_never_interleave_or_reuse_seq() {
    // Ping loop + keyboard ack + feature_state push share clones of one
    // SessionWriter; frames must arrive whole, seqs unique and strictly
    // increasing on the wire.
    use tele_dock_core::protocol::{FeatureStatePayload, PingPayload};
    let (server, _addr) = make_server("writers");
    let qr = server.start_pairing("127.0.0.1");
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let mut phone = PhoneClient::new("Mock Phone").unwrap();
    let mut client = phone.pair_with_qr(&qr).unwrap();
    let desktop = accept.join().unwrap().unwrap();

    const PER_THREAD: u64 = 40;
    let mut handles = Vec::new();
    for kind in 0..3 {
        let mut writer = desktop.writer().unwrap();
        handles.push(std::thread::spawn(move || {
            for i in 0..PER_THREAD {
                match kind {
                    0 => writer
                        .send_payload(
                            MessageType::Ping,
                            &PingPayload {
                                sent_at_ms: i as i64,
                            },
                        )
                        .unwrap(),
                    1 => writer
                        .send_payload(MessageType::Ack, &AckPayload { acked_seq: i })
                        .unwrap(),
                    _ => writer
                        .send_payload(
                            MessageType::FeatureState,
                            &FeatureStatePayload {
                                feature: "keyboard".into(),
                                on: i % 2 == 0,
                                mode: None,
                            },
                        )
                        .unwrap(),
                };
            }
        }));
    }
    for h in handles {
        h.join().unwrap();
    }
    let mut last_seq = 0u64;
    let mut counts = [0u64; 3];
    for _ in 0..PER_THREAD * 3 {
        let env = client.recv().expect("writer frame");
        assert!(env.seq > last_seq, "seq {} after {}", env.seq, last_seq);
        last_seq = env.seq;
        match env.msg_type {
            MessageType::Ping => counts[0] += 1,
            MessageType::Ack => counts[1] += 1,
            MessageType::FeatureState => counts[2] += 1,
            other => panic!("unexpected {other:?}"),
        }
    }
    assert_eq!(counts, [PER_THREAD; 3]);
}

#[test]
fn loopback_without_usb_claim_is_not_labelled_usb() {
    // A local client that did not pick the USB path is not a phone on a
    // cable, even on loopback. (A USB claim from a LAN peer is likewise
    // not USB; that case is covered by the classify unit tests, since a
    // test server cannot fake a LAN peer address.)
    let (server, _addr) = make_server("usb-lan");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Mock Phone").unwrap();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let _client = phone.pair_with_qr(&qr).unwrap();
    let desktop = accept.join().unwrap().unwrap();
    assert_eq!(desktop.transport_kind, ConnectionKind::Wifi);
}

#[test]
fn unpaired_loopback_usb_claim_grants_nothing() {
    // adb reverse exposes the desktop port on the phone's loopback, so
    // any phone app could dial it. Arrival over USB must grant nothing:
    // without a pairing credential or a known paired key the session is
    // rejected exactly like on Wi-Fi.
    let (server, addr) = make_server("usb-unpaired");
    let qr = server.start_pairing("127.0.0.1");
    let pc_key = qr.pc_pubkey().unwrap();
    let mut stranger = PhoneClient::new("Stranger").unwrap();
    stranger.transport_claim = Some("usb".into());
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    assert!(stranger.reconnect(addr, &pc_key).is_err());
    assert!(accept.join().unwrap().is_err());
    assert!(server.devices().is_empty());
}
