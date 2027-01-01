//! (Keyboard WiFi) end-to-end: mock phone -> desktop server -> keyboard
//! receiver with a mock injector.

use std::path::PathBuf;
use std::sync::Arc;
use tele_dock_core::grapheme::diff;
use tele_dock_core::keyboard::codes;
use tele_dock_core::protocol::{
    AckPayload, EditPayload, ErrorPayload, KeyKind, KeyPayload, MessageType, TextInsertPayload,
};
use tele_dock_core::settings::ConnectionKind;
use tele_dock_core::{
    DesktopServer, KeyboardContext, KeyboardHub, KeyboardOutcome, KeyboardReceiver, MockInjector,
    PhoneClient, Session, Store,
};

fn temp_store(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("tele-dock-kb-{}-{}", std::process::id(), tag));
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

/// Desktop-side session pump for tests: read envelopes, feed keyboard ones to
/// the receiver, ack/error back.
fn pump(
    mut desktop: Session,
    receiver: &mut KeyboardReceiver<MockInjector>,
    ctx: &KeyboardContext,
    count: usize,
) -> Session {
    let mut done = 0;
    while done < count {
        let env = desktop.recv().expect("desktop recv");
        match receiver.handle(&env, ctx) {
            KeyboardOutcome::Applied { seq } => {
                desktop
                    .send_payload(MessageType::Ack, &AckPayload { acked_seq: seq })
                    .unwrap();
                done += 1;
            }
            KeyboardOutcome::Rejected {
                seq,
                code,
                message,
                applied,
            } => {
                desktop
                    .send_payload(
                        MessageType::Error,
                        &ErrorPayload {
                            code: code.to_string(),
                            message,
                            seq: Some(seq),
                            applied_backspaces: (applied.backspaces > 0)
                                .then_some(applied.backspaces),
                            applied_text: (!applied.text.is_empty()).then_some(applied.text),
                            applied_keys: (applied.keys > 0).then_some(applied.keys),
                        },
                    )
                    .unwrap();
                done += 1;
            }
            // Claim/release barriers are queue items, never produced by
            // handle on a message envelope.
            KeyboardOutcome::Claimed
            | KeyboardOutcome::ClaimRejected { .. }
            | KeyboardOutcome::Released
            | KeyboardOutcome::Ignored => {}
        }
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
fn mock_phone_live_typing_bengali_with_acks() {
    let (server, _addr) = make_server("live");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Mock Phone").unwrap();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let mut client = phone.pair_with_qr(&qr).unwrap();
    let desktop = accept.join().unwrap().unwrap();
    let device_id = desktop.peer_id.clone().unwrap();

    // Live typing: Avro-style staged composition, diff per step.
    let steps = ["আ", "আম", "আমি", "আমি ", "আমি ভা", "আমি ভালো", "আমি ভালো আছি"];
    let mut seqs = Vec::new();
    let mut prev = "";
    for step in steps {
        let edit = diff(prev, step);
        let seq = client
            .send_payload(
                MessageType::Edit,
                &EditPayload {
                    backspaces: edit.backspaces,
                    text: edit.text,
                },
            )
            .unwrap();
        seqs.push(seq);
        prev = step;
    }
    // Enter + tab keys, then a Compose-style insert.
    seqs.push(
        client
            .send_payload(
                MessageType::Key,
                &KeyPayload {
                    key: KeyKind::Enter,
                    count: 1,
                },
            )
            .unwrap(),
    );
    seqs.push(
        client
            .send_payload(
                MessageType::TextInsert,
                &TextInsertPayload {
                    text: "ক্ষমা করবেন".into(),
                },
            )
            .unwrap(),
    );

    let hub = KeyboardHub::new();
    hub.claim(&device_id).unwrap();
    let mut receiver = KeyboardReceiver::new(hub.clone(), MockInjector::new());
    let ctx = KeyboardContext::new(&device_id);
    let _desktop = pump(desktop, &mut receiver, &ctx, seqs.len());
    for seq in &seqs {
        expect_ack(&mut client, *seq);
    }
    assert_eq!(receiver.injector().field, "আমি ভালো আছি\nক্ষমা করবেন");
    assert_eq!(hub.mirror(), "আমি ভালো আছি\nক্ষমা করবেন");
    assert_eq!(hub.owner().as_deref(), Some(device_id.as_str()));
}

#[test]
fn duplicate_keyboard_message_applied_once() {
    let (server, _addr) = make_server("dup");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Mock Phone").unwrap();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let mut client = phone.pair_with_qr(&qr).unwrap();
    let desktop = accept.join().unwrap().unwrap();
    let device_id = desktop.peer_id.clone().unwrap();

    // Same envelope (same seq) twice, then a fresh one.
    let env = tele_dock_core::Envelope::new(
        MessageType::TextInsert,
        50,
        serde_json::json!({"text": "এক"}),
    );
    client.send_envelope(&env).unwrap();
    client.send_envelope(&env).unwrap(); // duplicate: dropped by guard
    let fresh = tele_dock_core::Envelope::new(
        MessageType::TextInsert,
        51,
        serde_json::json!({"text": "বার"}),
    );
    client.send_envelope(&fresh).unwrap();
    // An out-of-order replay below the high-water mark is dropped too.
    let replay = tele_dock_core::Envelope::new(
        MessageType::TextInsert,
        49,
        serde_json::json!({"text": "ভুল"}),
    );
    client.send_envelope(&replay).unwrap();
    let last = tele_dock_core::Envelope::new(
        MessageType::TextInsert,
        52,
        serde_json::json!({"text": "!"}),
    );
    client.send_envelope(&last).unwrap();

    let hub = KeyboardHub::new();
    hub.claim(&device_id).unwrap();
    let mut receiver = KeyboardReceiver::new(hub, MockInjector::new());
    let ctx = KeyboardContext::new(&device_id);
    let _desktop = pump(desktop, &mut receiver, &ctx, 3);
    expect_ack(&mut client, 50);
    expect_ack(&mut client, 51);
    expect_ack(&mut client, 52);
    assert_eq!(receiver.injector().field, "একবার!");
}

#[test]
fn second_phone_gets_busy_error_feature_off_gets_off_error() {
    let (server, _addr) = make_server("busy");
    let hub = KeyboardHub::new();
    let mut receiver = KeyboardReceiver::new(hub.clone(), MockInjector::new());

    // Phone A pairs and types.
    let qr = server.start_pairing("127.0.0.1");
    let phone_a = PhoneClient::new("Phone A").unwrap();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let mut client_a = phone_a.pair_with_qr(&qr).unwrap();
    let desktop_a = accept.join().unwrap().unwrap();
    let id_a = desktop_a.peer_id.clone().unwrap();
    client_a
        .send_payload(
            MessageType::TextInsert,
            &TextInsertPayload { text: "A".into() },
        )
        .unwrap();
    hub.claim(&id_a).unwrap();
    let desktop_a = pump(desktop_a, &mut receiver, &KeyboardContext::new(&id_a), 1);
    expect_ack(&mut client_a, 2);

    // Phone B pairs too (pairing is allowed) but keyboard is busy.
    let qr = server.start_pairing("127.0.0.1");
    let phone_b = PhoneClient::new("Phone B").unwrap();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let mut client_b = phone_b.pair_with_qr(&qr).unwrap();
    let desktop_b = accept.join().unwrap().unwrap();
    let id_b = desktop_b.peer_id.clone().unwrap();
    client_b
        .send_payload(
            MessageType::TextInsert,
            &TextInsertPayload { text: "B".into() },
        )
        .unwrap();
    let desktop_b = pump(desktop_b, &mut receiver, &KeyboardContext::new(&id_b), 1);
    let env = client_b.recv().unwrap();
    assert_eq!(env.msg_type, MessageType::Error);
    let error: ErrorPayload = env.payload_as().unwrap();
    assert_eq!(error.code, codes::KEYBOARD_BUSY);
    assert_eq!(receiver.injector().field, "A");

    // A disconnects (claim released by the session loop); B claims
    // explicitly, then can type.
    hub.release(&id_a);
    hub.claim(&id_b).unwrap();
    drop(desktop_a);
    client_b
        .send_payload(
            MessageType::TextInsert,
            &TextInsertPayload { text: "B".into() },
        )
        .unwrap();
    let _desktop_b = pump(desktop_b, &mut receiver, &KeyboardContext::new(&id_b), 1);
    expect_ack(&mut client_b, 3);
    assert_eq!(receiver.injector().field, "AB");

    // Feature off for B: clear error, nothing injected.
    server.set_device_feature(&id_b, "keyboard", false).unwrap();
    assert!(!server.device_feature(&id_b, "keyboard"));
    client_b
        .send_payload(
            MessageType::TextInsert,
            &TextInsertPayload { text: "C".into() },
        )
        .unwrap();
    let mut ctx = KeyboardContext::new(&id_b);
    ctx.feature_on = server.device_feature(&id_b, "keyboard");
    let _desktop_b = pump(_desktop_b, &mut receiver, &ctx, 1);
    let env = client_b.recv().unwrap();
    let error: ErrorPayload = env.payload_as().unwrap();
    assert_eq!(error.code, codes::KEYBOARD_OFF);
    assert_eq!(receiver.injector().field, "AB");
}

#[test]
fn reconnect_sends_no_old_text() {
    let (server, addr) = make_server("reconnect");
    let qr = server.start_pairing("127.0.0.1");
    let phone = PhoneClient::new("Mock Phone").unwrap();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let mut client = phone.pair_with_qr(&qr).unwrap();
    let desktop = accept.join().unwrap().unwrap();
    let device_id = desktop.peer_id.clone().unwrap();
    let pc_pub = client.remote_static.clone();

    client
        .send_payload(
            MessageType::TextInsert,
            &TextInsertPayload {
                text: "পুরনো লেখা".into(),
            },
        )
        .unwrap();
    let hub = KeyboardHub::new();
    hub.claim(&device_id).unwrap();
    let mut receiver = KeyboardReceiver::new(hub.clone(), MockInjector::new());
    let ctx = KeyboardContext::new(&device_id);
    let desktop = pump(desktop, &mut receiver, &ctx, 1);
    expect_ack(&mut client, 2);
    assert_eq!(receiver.injector().field, "পুরনো লেখা");

    // Drop both ends, reconnect with the known key.
    drop(client);
    drop(desktop);
    hub.release(&device_id);
    // Reconnect + keyboard screen open re-claims explicitly.
    hub.claim(&device_id).unwrap();
    let accept = {
        let server = server.clone();
        std::thread::spawn(move || server.accept_one())
    };
    let mut client = phone.reconnect(addr, &pc_pub).unwrap();
    let desktop = accept.join().unwrap().unwrap();
    assert_eq!(desktop.transport_kind, ConnectionKind::Wifi);
    client
        .send_payload(
            MessageType::TextInsert,
            &TextInsertPayload {
                text: "নতুন".into()
            },
        )
        .unwrap();
    let _desktop = pump(desktop, &mut receiver, &ctx, 1);
    expect_ack(&mut client, 2);
    // Old text appears exactly once; only the new text was added.
    assert_eq!(receiver.injector().field, "পুরনো লেখানতুন");
}
