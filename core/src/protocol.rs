//! Wire protocol: JSON envelope inside Noise transport, u32 BE length-prefix
//! framing.

use crate::error::{CoreError, Result};
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use std::io::{Read, Write};

pub const PROTOCOL_VERSION: u32 = 1;
/// Max frame payload on the wire (ciphertext).
pub const MAX_MESSAGE_BYTES: usize = 64 * 1024;
/// Noise transport adds a 16-byte AEAD tag and caps a message at 65535 bytes;
/// plaintext envelope must fit under that.
pub const MAX_PLAINTEXT_BYTES: usize = 65535 - 16;
pub const RATE_LIMIT_MESSAGES: usize = 200;
/// Max grapheme clusters in one text_insert / edit payload.
pub const MAX_TEXT_GRAPHEMES: usize = 2000;
/// Max backspaces in one edit / key count in one key message.
pub const MAX_KEY_COUNT: u32 = 2000;
pub const RATE_LIMIT_WINDOW_MS: u64 = 10_000;

pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MessageType {
    Hello,
    PairRequest,
    PairResult,
    TextInsert,
    Key,
    Edit,
    Ping,
    Pong,
    Ack,
    FeatureState,
    /// Desktop -> phone: replace the keyboard box text (Clear All, deleting
    /// a selection in the mirror, paste into the mirror). The phone holds
    /// the Live diff until its next local edit, because Tele Dock itself is
    /// the foreground window while the desktop box is being used, so an
    /// immediate injection would land in Tele Dock instead of the target
    /// app and silently desync the baseline.
    KeyboardSetText,
    SettingsSync,
    ConnectionState,
    Error,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Envelope {
    pub v: u32,
    #[serde(rename = "type")]
    pub msg_type: MessageType,
    pub seq: u64,
    pub ts: i64,
    #[serde(default)]
    pub payload: serde_json::Value,
}

impl Envelope {
    pub fn new(msg_type: MessageType, seq: u64, payload: serde_json::Value) -> Self {
        Self {
            v: PROTOCOL_VERSION,
            msg_type,
            seq,
            ts: now_ms(),
            payload,
        }
    }

    pub fn encode(&self) -> Result<Vec<u8>> {
        let bytes = serde_json::to_vec(self)?;
        if bytes.len() > MAX_PLAINTEXT_BYTES {
            return Err(CoreError::Oversize {
                size: bytes.len(),
                max: MAX_PLAINTEXT_BYTES,
            });
        }
        Ok(bytes)
    }

    pub fn decode(bytes: &[u8]) -> Result<Self> {
        if bytes.len() > MAX_MESSAGE_BYTES {
            return Err(CoreError::Oversize {
                size: bytes.len(),
                max: MAX_MESSAGE_BYTES,
            });
        }
        // Peek at version first so a version mismatch is reported as such,
        // even if the rest of the shape changed in a newer protocol.
        let raw: serde_json::Value =
            serde_json::from_slice(bytes).map_err(|e| CoreError::Malformed(e.to_string()))?;
        let v = raw.get("v").and_then(|x| x.as_u64()).unwrap_or(0) as u32;
        if v != PROTOCOL_VERSION {
            return Err(CoreError::VersionMismatch {
                got: v,
                expected: PROTOCOL_VERSION,
            });
        }
        serde_json::from_value(raw).map_err(|e| CoreError::Malformed(e.to_string()))
    }

    pub fn payload_as<T: serde::de::DeserializeOwned>(&self) -> Result<T> {
        serde_json::from_value(self.payload.clone())
            .map_err(|e| CoreError::Malformed(e.to_string()))
    }
}

// Framing: u32 big-endian length prefix

pub fn write_frame<W: Write + ?Sized>(w: &mut W, payload: &[u8]) -> Result<()> {
    if payload.len() > MAX_MESSAGE_BYTES {
        return Err(CoreError::Oversize {
            size: payload.len(),
            max: MAX_MESSAGE_BYTES,
        });
    }
    w.write_all(&(payload.len() as u32).to_be_bytes())?;
    w.write_all(payload)?;
    w.flush()?;
    Ok(())
}

/// Returns Ok(None) on clean EOF before a new frame starts.
pub fn read_frame<R: Read + ?Sized>(r: &mut R) -> Result<Option<Vec<u8>>> {
    let mut header = [0u8; 4];
    match r.read_exact(&mut header) {
        Ok(()) => {}
        Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(e) => return Err(e.into()),
    }
    let len = u32::from_be_bytes(header) as usize;
    if len > MAX_MESSAGE_BYTES {
        // Do not try to read the body; caller closes the connection.
        return Err(CoreError::Oversize {
            size: len,
            max: MAX_MESSAGE_BYTES,
        });
    }
    let mut buf = vec![0u8; len];
    r.read_exact(&mut buf)?;
    Ok(Some(buf))
}

// Duplicate seq + rate limit guard

#[derive(Debug, Default)]
pub struct SeqTracker {
    last_seen: Option<u64>,
}

impl SeqTracker {
    pub fn new() -> Self {
        Self::default()
    }
    /// True if accepted (new), false if duplicate / out-of-order replay.
    pub fn accept(&mut self, seq: u64) -> bool {
        match self.last_seen {
            Some(last) if seq <= last => false,
            _ => {
                self.last_seen = Some(seq);
                true
            }
        }
    }
}

#[derive(Debug)]
pub struct RateLimiter {
    hits: VecDeque<u64>,
    limit: usize,
    window_ms: u64,
}

impl Default for RateLimiter {
    fn default() -> Self {
        Self::new(RATE_LIMIT_MESSAGES, RATE_LIMIT_WINDOW_MS)
    }
}

impl RateLimiter {
    pub fn new(limit: usize, window_ms: u64) -> Self {
        Self {
            hits: VecDeque::new(),
            limit,
            window_ms,
        }
    }
    /// True if this message is within budget at `now` (ms, monotonic-ish
    /// clock).
    pub fn allow(&mut self, now: u64) -> bool {
        while let Some(&front) = self.hits.front() {
            if now.saturating_sub(front) >= self.window_ms {
                self.hits.pop_front();
            } else {
                break;
            }
        }
        if self.hits.len() >= self.limit {
            return false;
        }
        self.hits.push_back(now);
        true
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum GuardVerdict {
    Accept,
    Duplicate,
    RateLimited,
}

#[derive(Debug, Default)]
pub struct SessionGuard {
    seq: SeqTracker,
    rate: RateLimiter,
}

impl SessionGuard {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn check(&mut self, seq: u64, now: u64) -> GuardVerdict {
        if !self.rate.allow(now) {
            return GuardVerdict::RateLimited;
        }
        if !self.seq.accept(seq) {
            return GuardVerdict::Duplicate;
        }
        GuardVerdict::Accept
    }
}

// Payloads

/// Canonical payload schemas: both Rust and Kotlin encode/decode exactly
/// these shapes. hello.features is an object map feature -> on/off, never a
/// list.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HelloPayload {
    pub device_name: String,
    pub app_version: String,
    pub protocol_version: u32,
    #[serde(default)]
    pub features: std::collections::BTreeMap<String, bool>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct PairRequestPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub token: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub code: Option<String>,
    pub phone_name: String,
    pub phone_id: String,
    /// User-selected path claim: "wifi" | "usb" | "bluetooth".
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transport: Option<String>,
}

/// Pair_result: {ok, pc_name, pc_pubkey_b64, error?} on both sides.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairResultPayload {
    pub ok: bool,
    pub pc_name: String,
    pub pc_pubkey_b64: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

/// Text_insert: {text} — Compose send / chunked long text (phone -> PC).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TextInsertPayload {
    pub text: String,
}

/// Key: {key, count} — key is "backspace" | "enter" | "tab".
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct KeyPayload {
    pub key: KeyKind,
    #[serde(default = "default_key_count")]
    pub count: u32,
}

fn default_key_count() -> u32 {
    1
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum KeyKind {
    Backspace,
    Enter,
    Tab,
}

impl KeyKind {
    pub fn wire(&self) -> &'static str {
        match self {
            KeyKind::Backspace => "backspace",
            KeyKind::Enter => "enter",
            KeyKind::Tab => "tab",
        }
    }
}

/// Edit: {backspaces, text} — one atomic Live-mode diff step: delete
/// `backspaces` edit units (one code point, emoji sequence as one; see
/// `grapheme::edit_units`) before the cursor, then insert `text`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EditPayload {
    pub backspaces: u32,
    pub text: String,
}

impl TextInsertPayload {
    pub fn validate(&self) -> Result<()> {
        validate_text(&self.text)
    }
}

impl EditPayload {
    pub fn validate(&self) -> Result<()> {
        if self.backspaces > MAX_KEY_COUNT {
            return Err(CoreError::Malformed(format!(
                "edit backspaces {} over limit {MAX_KEY_COUNT}",
                self.backspaces
            )));
        }
        validate_text(&self.text)
    }
}

impl KeyPayload {
    pub fn validate(&self) -> Result<()> {
        if self.count == 0 || self.count > MAX_KEY_COUNT {
            return Err(CoreError::Malformed(format!(
                "key count {} out of range 1..={MAX_KEY_COUNT}",
                self.count
            )));
        }
        Ok(())
    }
}

fn validate_text(text: &str) -> Result<()> {
    let graphemes = crate::grapheme::grapheme_count(text);
    if graphemes > MAX_TEXT_GRAPHEMES {
        return Err(CoreError::Oversize {
            size: graphemes,
            max: MAX_TEXT_GRAPHEMES,
        });
    }
    Ok(())
}

/// Ping/pong: {sent_at_ms} on both sides.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PingPayload {
    pub sent_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AckPayload {
    pub acked_seq: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FeatureStatePayload {
    pub feature: String,
    pub on: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mode: Option<String>,
}

/// Desktop -> phone keyboard box replacement; empty text is Clear All.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct KeyboardSetTextPayload {
    pub text: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConnectionStatePayload {
    pub active: String,
    pub latency_ms: Option<u64>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ErrorPayload {
    pub code: String,
    pub message: String,
    /// Seq of the rejected message, when the error answers one (keyboard
    /// rejection recovery on the phone).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub seq: Option<u64>,
    /// Partial injection only: how much of the rejected message was already
    /// applied on the PC before the failure, so the phone can advance its
    /// acked baseline by exactly that much and resync only the remainder
    /// (never.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub applied_backspaces: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub applied_text: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub applied_keys: Option<u32>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn envelope_round_trip_and_version_check() {
        let env = Envelope::new(MessageType::Ping, 7, serde_json::json!({"sent_at_ms": 1}));
        let bytes = env.encode().unwrap();
        let back = Envelope::decode(&bytes).unwrap();
        assert_eq!(back.seq, 7);
        assert_eq!(back.msg_type, MessageType::Ping);

        let bad = br#"{"v":99,"type":"ping","seq":1,"ts":0,"payload":{}}"#;
        assert!(matches!(
            Envelope::decode(bad),
            Err(CoreError::VersionMismatch { got: 99, .. })
        ));
        let unknown = br#"{"v":1,"type":"teleport","seq":1,"ts":0,"payload":{}}"#;
        assert!(matches!(
            Envelope::decode(unknown),
            Err(CoreError::Malformed(_))
        ));
    }

    #[test]
    fn framing_round_trip_and_oversize() {
        let mut buf = Vec::new();
        write_frame(&mut buf, b"hello").unwrap();
        let mut slice: &[u8] = &buf;
        assert_eq!(read_frame(&mut slice).unwrap().unwrap(), b"hello");
        assert!(read_frame(&mut slice).unwrap().is_none());

        // Header announcing >64KiB is rejected without reading the body.
        let mut evil = (MAX_MESSAGE_BYTES as u32 + 1).to_be_bytes().to_vec();
        evil.extend_from_slice(b"x");
        let mut s: &[u8] = &evil;
        assert!(matches!(
            read_frame(&mut s),
            Err(CoreError::Oversize { .. })
        ));
    }

    #[test]
    fn duplicate_seq_dropped() {
        let mut t = SeqTracker::new();
        assert!(t.accept(1));
        assert!(t.accept(2));
        assert!(!t.accept(2)); // duplicate
        assert!(!t.accept(1)); // replay
        assert!(t.accept(3));
    }

    #[test]
    fn rate_limit_counts_every_message_type() {
        // The guard is type-agnostic: keyboard, compose, resync (edit),
        // settings and feature messages all spend the same budget, so no type
        // can flood past the limit.
        let types = [
            MessageType::Hello,
            MessageType::PairRequest,
            MessageType::TextInsert,
            MessageType::Key,
            MessageType::Edit,
            MessageType::Ping,
            MessageType::Pong,
            MessageType::Ack,
            MessageType::FeatureState,
            MessageType::SettingsSync,
            MessageType::ConnectionState,
            MessageType::Error,
        ];
        let mut guard = SessionGuard::new();
        let mut seq = 0u64;
        for _ in 0..200 {
            seq += 1;
            let _ty = types[(seq as usize) % types.len()];
            assert_eq!(guard.check(seq, 5_000), GuardVerdict::Accept);
        }
        seq += 1;
        assert_eq!(guard.check(seq, 5_000), GuardVerdict::RateLimited);
        // A multi-message flush spends one slot per message: the 201st
        // message of any type inside the window is rejected.
        assert_eq!(guard.check(seq + 1, 14_999), GuardVerdict::RateLimited);
        assert_eq!(guard.check(seq + 1, 15_000), GuardVerdict::Accept);
    }

    #[test]
    fn error_payload_applied_fields_are_optional() {
        let plain = serde_json::to_value(ErrorPayload {
            code: "keyboard_busy".into(),
            message: "busy".into(),
            seq: Some(3),
            applied_backspaces: None,
            applied_text: None,
            applied_keys: None,
        })
        .unwrap();
        assert_eq!(
            plain,
            serde_json::json!({"code": "keyboard_busy", "message": "busy", "seq": 3})
        );
        let partial: ErrorPayload = serde_json::from_value(serde_json::json!({
            "code": "inject_failed_partial", "message": "partial", "seq": 4,
            "applied_backspaces": 1, "applied_text": "আম", "applied_keys": 0
        }))
        .unwrap();
        assert_eq!(partial.applied_backspaces, Some(1));
        assert_eq!(partial.applied_text.as_deref(), Some("আম"));
        assert_eq!(partial.applied_keys, Some(0));
    }

    #[test]
    fn rate_limit_200_per_10s() {
        let mut rl = RateLimiter::default();
        for i in 0..200 {
            assert!(rl.allow(1_000 + i), "message {i} should pass");
        }
        assert!(!rl.allow(1_500), "201st inside window must be rejected");
        assert!(rl.allow(11_001), "after window slides it passes again");
    }
}
