//! Cross-implementation vectors: strings encoded by the Kotlin protocol code
//! must decode in Rust (and the QR payload Kotlin builds must parse).

use tele_dock_core::pairing::QrPayload;
use tele_dock_core::protocol::{
    EditPayload, Envelope, HelloPayload, KeyKind, KeyPayload, MessageType, PairRequestPayload,
    PairResultPayload, PingPayload, TextInsertPayload,
};
use tele_dock_core::settings::{Settings, Theme};

fn vectors() -> serde_json::Value {
    let path = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../tests/cross_impl_vectors.json"
    );
    let raw = std::fs::read_to_string(path).expect("vectors file");
    serde_json::from_str(&raw).expect("vectors json")
}

fn envelope(v: &serde_json::Value, key: &str) -> Envelope {
    Envelope::decode(v[key].as_str().unwrap().as_bytes()).expect("decode envelope")
}

#[test]
fn kotlin_qr_payload_parses_in_rust() {
    let v = vectors();
    let qr = QrPayload::from_json(v["kotlin_qr"].as_str().unwrap()).expect("kotlin QR parses");
    assert_eq!(qr.pc_name, "My PC");
    assert_eq!(qr.port, 47110);
    assert_eq!(qr.fingerprint.len(), 64, "full fingerprint in QR");
    assert_eq!(qr.pc_pubkey().unwrap(), (0u8..32).collect::<Vec<_>>());
}

#[test]
fn kotlin_payloads_decode_in_rust() {
    let v = vectors();
    let hello = envelope(&v, "kotlin_hello");
    assert_eq!(hello.msg_type, MessageType::Hello);
    let hello: HelloPayload = hello.payload_as().unwrap();
    assert_eq!(hello.features.get("keyboard"), Some(&true));
    assert_eq!(hello.features.get("microphone"), Some(&false));

    let ping: PingPayload = envelope(&v, "kotlin_ping").payload_as().unwrap();
    assert_eq!(ping.sent_at_ms, 4242);

    let result: PairResultPayload = envelope(&v, "kotlin_pair_result").payload_as().unwrap();
    assert!(result.ok);
    assert_eq!(result.pc_name, "My PC");
    assert!(!result.pc_pubkey_b64.is_empty());

    let request: PairRequestPayload = envelope(&v, "kotlin_pair_request").payload_as().unwrap();
    assert_eq!(request.code.as_deref(), Some("123456"));
    assert_eq!(request.phone_id, "phone-1");

    // Settings_sync payload is the Settings object itself, no wrapper.
    let settings: Settings = envelope(&v, "kotlin_settings_sync").payload_as().unwrap();
    assert_eq!(settings.theme, Theme::Light);
    assert_eq!(settings.shared_updated_at, Some(200));
    assert!(
        !settings.microphone.wpm_enabled,
        "default must match Kotlin"
    );
    assert_eq!(settings.active_mic_preset_id, "flat");
}

#[test]
fn kotlin_keyboard_payloads_decode_in_rust() {
    let v = vectors();
    let insert_env = envelope(&v, "kotlin_text_insert");
    assert_eq!(insert_env.msg_type, MessageType::TextInsert);
    let insert: TextInsertPayload = insert_env.payload_as().unwrap();
    assert_eq!(insert.text, "আমি ভালো আছি");
    insert.validate().unwrap();

    let key_env = envelope(&v, "kotlin_key");
    assert_eq!(key_env.msg_type, MessageType::Key);
    let key: KeyPayload = key_env.payload_as().unwrap();
    assert_eq!(key.key, KeyKind::Backspace);
    assert_eq!(key.count, 3);

    let edit_env = envelope(&v, "kotlin_edit");
    assert_eq!(edit_env.msg_type, MessageType::Edit);
    let edit: EditPayload = edit_env.payload_as().unwrap();
    assert_eq!(edit.backspaces, 2);
    assert_eq!(edit.text, "ক্ষ");
}
