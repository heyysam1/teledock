//! Local persistence: PC identity, paired devices, settings.

use crate::error::{CoreError, Result};
use crate::protocol::now_ms;
use crate::settings::{ConnectionKind, Settings};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use rand::RngCore;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};

pub const STORE_SCHEMA_VERSION: u32 = 1;

pub fn new_id() -> String {
    let mut b = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut b);
    b[6] = (b[6] & 0x0f) | 0x40; // uuid v4 shape
    b[8] = (b[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9], b[10], b[11], b[12],
        b[13], b[14], b[15]
    )
}

/// X25519 static identity (Noise). Private key never leaves the device.
#[derive(Debug, Clone)]
pub struct Identity {
    pub private_key: Vec<u8>,
    pub public_key: Vec<u8>,
}

impl Identity {
    pub fn generate() -> Result<Self> {
        let params: snow::params::NoiseParams = "Noise_IK_25519_ChaChaPoly_SHA256"
            .parse()
            .map_err(|e: snow::Error| CoreError::Noise(e.to_string()))?;
        let kp = snow::Builder::new(params).generate_keypair()?;
        Ok(Self {
            private_key: kp.private,
            public_key: kp.public,
        })
    }
    pub fn public_key_b64(&self) -> String {
        B64.encode(&self.public_key)
    }

    /// True when the private and public halves really are one X25519 keypair.
    pub fn is_valid_pair(&self) -> bool {
        if self.private_key.len() != 32 || self.public_key.len() != 32 {
            return false;
        }
        let params: snow::params::NoiseParams = match "Noise_IK_25519_ChaChaPoly_SHA256".parse() {
            Ok(p) => p,
            Err(_) => return false,
        };
        let probe = match Identity::generate() {
            Ok(id) => id,
            Err(_) => return false,
        };
        let mut initiator = match snow::Builder::new(params.clone())
            .local_private_key(&probe.private_key)
            .and_then(|b| b.remote_public_key(&self.public_key))
            .and_then(|b| b.build_initiator())
        {
            Ok(hs) => hs,
            Err(_) => return false,
        };
        let mut responder = match snow::Builder::new(params)
            .local_private_key(&self.private_key)
            .and_then(|b| b.build_responder())
        {
            Ok(hs) => hs,
            Err(_) => return false,
        };
        let mut buf = vec![0u8; 65535];
        let mut payload = vec![0u8; 65535];
        match initiator.write_message(b"pair-check", &mut buf) {
            Ok(n) => responder.read_message(&buf[..n], &mut payload).is_ok(),
            Err(_) => false,
        }
    }
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct DeviceFeatures {
    #[serde(default = "default_true")]
    pub keyboard: bool,
    #[serde(default = "default_true")]
    pub microphone: bool,
    #[serde(default = "default_true")]
    pub webcam: bool,
}

impl Default for DeviceFeatures {
    fn default() -> Self {
        Self {
            keyboard: true,
            microphone: true,
            webcam: true,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct PairedDevice {
    /// Server-generated id, unique per public key. Never the phone_id: a
    /// phone_id is a claim, the static key is the identity.
    pub id: String,
    /// Phone_id claimed at pairing; one phone_id may not pair two keys.
    #[serde(default)]
    pub phone_id: Option<String>,
    pub name: String,
    /// Phone static public key, base64.
    pub public_key: String,
    pub paired_at: i64,
    pub last_connected_at: Option<i64>,
    pub last_connection: Option<ConnectionKind>,
    pub features: DeviceFeatures,
    pub revoked: bool,
}

impl Default for PairedDevice {
    fn default() -> Self {
        Self {
            id: new_id(),
            phone_id: None,
            name: String::new(),
            public_key: String::new(),
            paired_at: now_ms(),
            last_connected_at: None,
            last_connection: None,
            features: DeviceFeatures::default(),
            revoked: false,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
struct StoreFile {
    schema_version: u32,
    pc_name: String,
    pc_private_key_b64: String,
    pc_public_key_b64: String,
    devices: Vec<PairedDevice>,
    settings: Settings,
    /// Per-app keyboard rules: exe name (lowercase) -> allowed.
    #[serde(default)]
    keyboard_app_rules: std::collections::HashMap<String, bool>,
}

impl Default for StoreFile {
    fn default() -> Self {
        Self {
            schema_version: STORE_SCHEMA_VERSION,
            pc_name: String::new(),
            pc_private_key_b64: String::new(),
            pc_public_key_b64: String::new(),
            devices: Vec::new(),
            settings: Settings::default(),
            keyboard_app_rules: std::collections::HashMap::new(),
        }
    }
}

pub struct Store {
    path: PathBuf,
    pub pc_name: String,
    pub identity: Identity,
    pub devices: Vec<PairedDevice>,
    pub settings: Settings,
    pub keyboard_app_rules: std::collections::HashMap<String, bool>,
    /// Set when load had to fall back to defaults; path of the backup kept.
    pub recovered_backup: Option<PathBuf>,
}

impl Store {
    /// Load from `path`, creating a fresh identity on first run.
    pub fn load(path: &Path, default_pc_name: &str) -> Result<Self> {
        if !path.exists() {
            let store = Self::fresh(path.to_path_buf(), default_pc_name)?;
            store.save()?;
            return Ok(store);
        }
        let raw = std::fs::read(path)?;
        let parsed: std::result::Result<StoreFile, _> = serde_json::from_slice(&raw);
        let file = match parsed {
            Ok(f)
                if f.schema_version <= STORE_SCHEMA_VERSION && !f.pc_private_key_b64.is_empty() =>
            {
                f
            }
            _ => {
                let backup = write_scrubbed_backup(path)?;
                let mut store = Self::fresh(path.to_path_buf(), default_pc_name)?;
                store.recovered_backup = Some(backup);
                store.save()?;
                return Ok(store);
            }
        };
        // A corrupt stored key must not hard-fail the app: keep devices and
        // settings, regenerate the identity, keep a key-free backup.
        let keys = (
            B64.decode(&file.pc_private_key_b64),
            B64.decode(&file.pc_public_key_b64),
        );
        let (private_key, public_key, recovered_backup) = match keys {
            // Both halves must decode, be 32 bytes, AND be one real keypair:
            // a mismatched pair would advertise a fingerprint/QR key this PC
            // cannot complete a handshake for.
            (Ok(priv_key), Ok(pub_key))
                if Identity {
                    private_key: priv_key.clone(),
                    public_key: pub_key.clone(),
                }
                .is_valid_pair() =>
            {
                (priv_key, pub_key, None)
            }
            _ => {
                let backup = write_scrubbed_backup(path)?;
                let identity = Identity::generate()?;
                (identity.private_key, identity.public_key, Some(backup))
            }
        };
        let mut settings = file.settings;
        settings.sanitize();
        let store = Self {
            path: path.to_path_buf(),
            pc_name: if file.pc_name.is_empty() {
                default_pc_name.to_string()
            } else {
                file.pc_name
            },
            identity: Identity {
                private_key,
                public_key,
            },
            devices: file.devices,
            settings,
            keyboard_app_rules: file.keyboard_app_rules,
            recovered_backup,
        };
        if store.recovered_backup.is_some() {
            store.save()?;
        }
        Ok(store)
    }

    fn fresh(path: PathBuf, pc_name: &str) -> Result<Self> {
        Ok(Self {
            path,
            pc_name: pc_name.to_string(),
            identity: Identity::generate()?,
            devices: Vec::new(),
            settings: Settings::default(),
            keyboard_app_rules: std::collections::HashMap::new(),
            recovered_backup: None,
        })
    }

    /// Atomic save: write tmp file in the same directory, fsync, rename over.
    pub fn save(&self) -> Result<()> {
        let file = StoreFile {
            schema_version: STORE_SCHEMA_VERSION,
            pc_name: self.pc_name.clone(),
            pc_private_key_b64: B64.encode(&self.identity.private_key),
            pc_public_key_b64: B64.encode(&self.identity.public_key),
            devices: self.devices.clone(),
            settings: self.settings.clone(),
            keyboard_app_rules: self.keyboard_app_rules.clone(),
        };
        let json = serde_json::to_vec_pretty(&file)?;
        if let Some(parent) = self.path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let tmp = self.path.with_extension("json.tmp");
        {
            use std::io::Write;
            // The store holds the PC private key: owner-only where the OS
            // supports it (0600 on Unix; on Windows it inherits the user
            // profile ACL of the app-data folder).
            let mut options = std::fs::OpenOptions::new();
            options.write(true).create(true).truncate(true);
            #[cfg(unix)]
            {
                use std::os::unix::fs::OpenOptionsExt;
                options.mode(0o600);
            }
            let mut f = options.open(&tmp)?;
            f.write_all(&json)?;
            f.sync_all()?;
        }
        std::fs::rename(&tmp, &self.path)?;
        restrict_permissions(&self.path);
        Ok(())
    }

    pub fn find_by_pubkey(&self, public_key: &[u8]) -> Option<&PairedDevice> {
        let b64 = B64.encode(public_key);
        self.devices.iter().find(|d| d.public_key == b64)
    }

    /// Known and not revoked: allowed to reconnect without pairing.
    pub fn is_known_active(&self, public_key: &[u8]) -> bool {
        self.find_by_pubkey(public_key)
            .map(|d| !d.revoked)
            .unwrap_or(false)
    }

    /// True when `phone_id` is already paired to a different public key.
    pub fn phone_id_conflict(&self, public_key: &[u8], phone_id: Option<&str>) -> bool {
        let Some(phone_id) = phone_id.filter(|s| !s.trim().is_empty()) else {
            return false;
        };
        let b64 = B64.encode(public_key);
        self.devices
            .iter()
            .any(|d| !d.revoked && d.phone_id.as_deref() == Some(phone_id) && d.public_key != b64)
    }

    /// Insert or refresh a device after successful pairing.
    pub fn upsert_paired_device(
        &mut self,
        name: &str,
        public_key: &[u8],
        phone_id: Option<&str>,
    ) -> Result<PairedDevice> {
        // An empty phone_id is a malformed claim, not "no claim": storing it
        // (or silently dropping it) would let every broken client share one
        // identity slot.
        if let Some(pid) = phone_id {
            if pid.trim().is_empty() {
                return Err(CoreError::Invalid("empty phone_id".into()));
            }
        }
        if self.phone_id_conflict(public_key, phone_id) {
            return Err(CoreError::Invalid(
                "phone_id already paired with a different key".into(),
            ));
        }
        let b64 = B64.encode(public_key);
        if let Some(d) = self.devices.iter_mut().find(|d| d.public_key == b64) {
            d.name = name.to_string();
            if let Some(pid) = phone_id.filter(|s| !s.is_empty()) {
                d.phone_id = Some(pid.to_string());
            }
            d.revoked = false;
            d.last_connected_at = Some(now_ms());
            return Ok(d.clone());
        }
        let device = PairedDevice {
            id: new_id(),
            phone_id: phone_id.filter(|s| !s.is_empty()).map(|s| s.to_string()),
            name: name.to_string(),
            public_key: b64,
            paired_at: now_ms(),
            last_connected_at: Some(now_ms()),
            ..Default::default()
        };
        self.devices.push(device.clone());
        Ok(device)
    }

    pub fn touch_connected(&mut self, public_key: &[u8], kind: ConnectionKind) {
        let b64 = B64.encode(public_key);
        if let Some(d) = self.devices.iter_mut().find(|d| d.public_key == b64) {
            d.last_connected_at = Some(now_ms());
            d.last_connection = Some(kind);
        }
    }

    pub fn revoke(&mut self, device_id: &str) -> bool {
        if let Some(d) = self.devices.iter_mut().find(|d| d.id == device_id) {
            d.revoked = true;
            true
        } else {
            false
        }
    }

    /// Permanently forget a revoked device.
    pub fn delete_device(&mut self, device_id: &str) -> bool {
        let before = self.devices.len();
        self.devices.retain(|d| !(d.id == device_id && d.revoked));
        self.devices.len() != before
    }
}

fn backup_path(path: &Path) -> PathBuf {
    let stamp = now_ms();
    path.with_extension(format!("json.bak-{stamp}"))
}

/// Backup copy with the PC private key scrubbed out: a backup must never
/// become a second copy of the key.
fn write_scrubbed_backup(path: &Path) -> Result<PathBuf> {
    let backup = backup_path(path);
    let raw = std::fs::read(path)?;
    let text = String::from_utf8_lossy(&raw);
    let scrubbed = scrub_private_key(&text);
    std::fs::write(&backup, scrubbed.as_bytes())?;
    restrict_permissions(&backup);
    Ok(backup)
}

/// Scrub EVERY occurrence of the private key from a backup copy: every
/// `pc_private_key_b64` field (a corrupt file can carry duplicates.
fn scrub_private_key(text: &str) -> String {
    let marker = "\"pc_private_key_b64\"";
    // Pass 1: collect the secret values and blank every field occurrence.
    let mut secrets: Vec<String> = Vec::new();
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(start) = rest.find(marker) {
        let after_marker = &rest[start + marker.len()..];
        let Some(colon) = after_marker.find(':') else {
            // Marker with no value structure after it: truncate rather than
            // risk copying a secret we cannot parse.
            rest = &rest[..start];
            break;
        };
        // Between the marker and the colon there may only be whitespace;
        // otherwise this is the marker text inside some other string, and the
        // colon belongs to a different field.
        if !after_marker[..colon].trim().is_empty() {
            out.push_str(&rest[..start + marker.len()]);
            rest = after_marker;
            continue;
        }
        let value = after_marker[colon + 1..].trim_start();
        let skipped_ws = after_marker[colon + 1..].len() - value.len();
        if value.starts_with('[') || value.starts_with('{') {
            // Secret wrapped in an array/object in a corrupt file, e.g.
            // "pc_private_key_b64":["SECRET"]: every string literal inside
            // the value is suspect, so blank them all (and remember them for
            // the pass-2 sweep).
            let Some(end) = scan_balanced(value) else {
                rest = &rest[..start];
                break;
            };
            let scrubbed_span = scrub_string_literals(&value[..end], &mut secrets);
            out.push_str(&rest[..start + marker.len() + colon + 1 + skipped_ws]);
            out.push_str(&scrubbed_span);
            rest = &value[end..];
            continue;
        }
        if !value.starts_with('"') {
            // Non-string scalar value (null/number/bool in a corrupt file):
            // no secret string to scrub here; move past the marker.
            out.push_str(&rest[..start + marker.len()]);
            rest = after_marker;
            continue;
        }
        // Find the closing quote, honouring backslash escapes.
        let bytes = value.as_bytes();
        let mut close = None;
        let mut i = 1;
        while i < bytes.len() {
            match bytes[i] {
                b'\\' => i += 1,
                b'"' => {
                    close = Some(i);
                    break;
                }
                _ => {}
            }
            i += 1;
        }
        let Some(close) = close else {
            // Unterminated string: truncate before the marker rather than
            // copy a secret we cannot delimit.
            rest = &rest[..start];
            break;
        };
        let secret = &value[1..close];
        if !secret.is_empty() {
            secrets.push(secret.to_string());
        }
        out.push_str(&rest[..start + marker.len() + colon + 1 + skipped_ws + 1]);
        out.push('"');
        rest = &value[close + 1..];
    }
    out.push_str(rest);
    // Pass 2: the secret value may also sit elsewhere in the file (copied
    // into another field); remove those occurrences too.
    for secret in &secrets {
        out = out.replace(secret.as_str(), "");
    }
    out
}

/// End index (exclusive) of the balanced `[...]` / `{...}` value at the start
/// of `value`, honouring string literals and escapes.
fn scan_balanced(value: &str) -> Option<usize> {
    let bytes = value.as_bytes();
    let mut stack: Vec<u8> = Vec::new();
    let mut in_string = false;
    let mut i = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if in_string {
            match b {
                b'\\' => i += 1, // skip the escaped byte too
                b'"' => in_string = false,
                _ => {}
            }
        } else {
            match b {
                b'"' => in_string = true,
                b'[' => stack.push(b']'),
                b'{' => stack.push(b'}'),
                b']' | b'}' => {
                    if stack.pop() != Some(b) {
                        return None;
                    }
                    if stack.is_empty() {
                        return Some(i + 1);
                    }
                }
                _ => {}
            }
        }
        i += 1;
    }
    None
}

/// Blank every string literal in `span`, collecting the removed contents into
/// `secrets` so copies elsewhere in the file are swept too.
fn scrub_string_literals(span: &str, secrets: &mut Vec<String>) -> String {
    let bytes = span.as_bytes();
    let mut out = String::with_capacity(span.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] != b'"' {
            // Copy the run up to the next string literal. Structural
            // characters are ASCII, so byte indices stay on char bounds.
            let next = span[i..].find('"').map(|p| i + p).unwrap_or(span.len());
            out.push_str(&span[i..next]);
            i = next;
            continue;
        }
        // Find the closing quote, honouring backslash escapes.
        let mut close = None;
        let mut j = i + 1;
        while j < bytes.len() {
            match bytes[j] {
                b'\\' => j += 1,
                b'"' => {
                    close = Some(j);
                    break;
                }
                _ => {}
            }
            j += 1;
        }
        let Some(close) = close else {
            // Unterminated literal: drop the rest rather than copy it.
            break;
        };
        let secret = &span[i + 1..close];
        if !secret.is_empty() {
            secrets.push(secret.to_string());
        }
        out.push_str("\"\"");
        i = close + 1;
    }
    out
}

fn restrict_permissions(path: &Path) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
    }
    #[cfg(not(unix))]
    let _ = path;
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_store_path(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("tele-dock-test-{}-{tag}", new_id()));
        std::fs::create_dir_all(&dir).unwrap();
        dir.join("store.json")
    }

    #[test]
    fn save_load_round_trip_keeps_identity_and_devices() {
        let path = temp_store_path("roundtrip");
        let mut store = Store::load(&path, "Test-PC").unwrap();
        let pubkey = store.identity.public_key.clone();
        store
            .upsert_paired_device("Pixel", &[1u8; 32], Some("phone-1"))
            .unwrap();
        store.settings.theme = crate::settings::Theme::Light;
        store.save().unwrap();

        let loaded = Store::load(&path, "Other").unwrap();
        assert_eq!(loaded.identity.public_key, pubkey);
        assert_eq!(loaded.pc_name, "Test-PC");
        assert_eq!(loaded.devices.len(), 1);
        assert!(loaded.is_known_active(&[1u8; 32]));
        assert_eq!(loaded.settings.theme, crate::settings::Theme::Light);
        assert!(loaded.recovered_backup.is_none());
    }

    #[test]
    fn corrupt_file_recovers_with_backup() {
        let path = temp_store_path("corrupt");
        std::fs::write(&path, b"{not json at all").unwrap();
        let store = Store::load(&path, "Test-PC").unwrap();
        let backup = store.recovered_backup.clone().expect("backup recorded");
        assert!(backup.exists(), "backup file kept");
        assert_eq!(std::fs::read(&backup).unwrap(), b"{not json at all");
        assert!(store.devices.is_empty());
        // The store file itself is valid again.
        let reloaded = Store::load(&path, "Test-PC").unwrap();
        assert!(reloaded.recovered_backup.is_none());
        assert_eq!(reloaded.identity.public_key, store.identity.public_key);
    }

    #[test]
    fn future_schema_version_recovers_with_backup() {
        let path = temp_store_path("future");
        std::fs::write(
            &path,
            br#"{"schema_version":999,"pc_private_key_b64":"AA==","pc_public_key_b64":"AA=="}"#,
        )
        .unwrap();
        let store = Store::load(&path, "Test-PC").unwrap();
        assert!(store.recovered_backup.is_some());
    }

    #[test]
    fn mismatched_keypair_regenerates_and_keeps_devices() {
        let path = temp_store_path("mismatch");
        let mut store = Store::load(&path, "Test-PC").unwrap();
        let old_pub = store.identity.public_key.clone();
        store
            .upsert_paired_device("Pixel", &[3u8; 32], Some("phone-1"))
            .unwrap();
        store.save().unwrap();
        drop(store);
        // Swap in another identity's public half: well-formed base64, 32
        // bytes, but not the pair of the stored private key.
        let other = Identity::generate().unwrap();
        let raw = std::fs::read_to_string(&path).unwrap();
        let corrupted = raw.replace(&B64.encode(&old_pub), &B64.encode(&other.public_key));
        assert_ne!(corrupted, raw);
        std::fs::write(&path, corrupted).unwrap();

        let recovered = Store::load(&path, "Test-PC").expect("must not hard-fail");
        assert!(recovered.recovered_backup.is_some(), "backup kept");
        assert_ne!(recovered.identity.public_key, old_pub);
        assert_ne!(recovered.identity.public_key, other.public_key);
        assert!(recovered.identity.is_valid_pair());
        assert_eq!(recovered.devices.len(), 1, "devices survive recovery");
        // And the recovered identity is stable across reloads.
        let reloaded = Store::load(&path, "Test-PC").unwrap();
        assert_eq!(reloaded.identity.public_key, recovered.identity.public_key);
        assert!(reloaded.recovered_backup.is_none());
    }

    #[test]
    fn identity_pair_check_rejects_swapped_halves() {
        let a = Identity::generate().unwrap();
        let b = Identity::generate().unwrap();
        assert!(a.is_valid_pair());
        let swapped = Identity {
            private_key: a.private_key.clone(),
            public_key: b.public_key.clone(),
        };
        assert!(!swapped.is_valid_pair());
        let mut flipped = a.clone();
        // A meaningful scalar bit (X25519 clamping clears the low bits of
        // byte 0, so flipping one of those would still be the same key).
        flipped.private_key[10] ^= 0x40;
        assert!(!flipped.is_valid_pair());
    }

    #[test]
    fn scrub_removes_every_occurrence_of_the_key() {
        let secret = "c2VjcmV0LWtleS12YWx1ZQ==";
        let other_secret = "b3RoZXItc2VjcmV0";
        let text = format!(
            r#"{{"pc_name":"copied {secret} here","pc_private_key_b64":"{secret}",
                "nested":{{"pc_private_key_b64" : "{other_secret}"}},
                "again":"{other_secret}","pc_public_key_b64":"cHVi"}}"#
        );
        let scrubbed = scrub_private_key(&text);
        assert!(!scrubbed.contains(secret), "secret leaked: {scrubbed}");
        assert!(
            !scrubbed.contains(other_secret),
            "secret leaked: {scrubbed}"
        );
        assert_eq!(scrubbed.matches("\"pc_private_key_b64\"").count(), 2);
        assert!(scrubbed.contains("\"pc_public_key_b64\":\"cHVi\""));
        // Non-string and missing values do not eat following fields.
        let odd = r#"{"pc_private_key_b64":null,"pc_name":"Keep Me"}"#;
        assert_eq!(scrub_private_key(odd), odd);
        let plain = r#"{"pc_name":"No Key Here"}"#;
        assert_eq!(scrub_private_key(plain), plain);
    }

    #[test]
    fn scrub_removes_secret_wrapped_in_array_or_object() {
        // The secret array-wrapped under the private-key field must not
        // survive into the backup, and neither must a plain copy of it
        // elsewhere in the file.
        let secret = "U0VDUkVULUtFWS1WQUxVRQ==";
        let text = format!(
            r#"{{"pc_private_key_b64":["{secret}"],"pc_name":"copied {secret}","keep":"me"}}"#
        );
        let scrubbed = scrub_private_key(&text);
        assert!(!scrubbed.contains(secret), "secret leaked: {scrubbed}");
        assert!(
            scrubbed.contains(r#""pc_private_key_b64":[""]"#),
            "{scrubbed}"
        );
        assert!(
            scrubbed.contains(r#""keep":"me""#),
            "following fields kept: {scrubbed}"
        );

        // Object-wrapped and nested forms, with brackets inside strings.
        let obj_secret = "b2JqZWN0LXNlY3JldA==";
        let text = format!(
            r#"{{"pc_private_key_b64":{{"k":"{obj_secret}","nested":["x]y","{obj_secret}"]}},"pc_name":"Keep"}}"#
        );
        let scrubbed = scrub_private_key(&text);
        assert!(!scrubbed.contains(obj_secret), "secret leaked: {scrubbed}");
        assert!(
            !scrubbed.contains("x]y"),
            "wrapped strings blanked: {scrubbed}"
        );
        assert!(scrubbed.contains(r#""pc_name":"Keep""#), "{scrubbed}");

        // Unbalanced wrapped value: truncate before the marker rather than
        // copy a secret that cannot be delimited.
        let text = format!(r#"{{"pc_name":"A","pc_private_key_b64":["{secret}""#);
        let scrubbed = scrub_private_key(&text);
        assert!(!scrubbed.contains(secret), "secret leaked: {scrubbed}");

        // End to end: the backup file Store::load keeps has no secret.
        let path = temp_store_path("wrappedsecret");
        std::fs::write(
            &path,
            format!(
                r#"{{"schema_version":999,"pc_private_key_b64":["{secret}"],"pc_public_key_b64":"AA=="}}"#
            ),
        )
        .unwrap();
        let store = Store::load(&path, "Test-PC").unwrap();
        let backup = store.recovered_backup.clone().expect("backup recorded");
        let backup_text = std::fs::read_to_string(&backup).unwrap();
        assert!(
            !backup_text.contains(secret),
            "secret leaked into backup: {backup_text}"
        );
    }

    #[test]
    fn revoked_device_frees_phone_id_and_can_be_deleted() {
        let path = temp_store_path("revokedphoneid");
        let mut store = Store::load(&path, "Test-PC").unwrap();
        let old = store
            .upsert_paired_device("Pixel", &[4u8; 32], Some("phone-1"))
            .unwrap();
        // Active device: same phone_id, different key -> conflict, and an
        // active device cannot be deleted.
        assert!(store.phone_id_conflict(&[5u8; 32], Some("phone-1")));
        assert!(!store.delete_device(&old.id));
        // Revoke frees the phone_id for the phone's regenerated key.
        assert!(store.revoke(&old.id));
        assert!(!store.phone_id_conflict(&[5u8; 32], Some("phone-1")));
        let new = store
            .upsert_paired_device("Pixel", &[5u8; 32], Some("phone-1"))
            .unwrap();
        assert_ne!(new.id, old.id);
        assert!(store.is_known_active(&[5u8; 32]));
        // The stale revoked record can now be deleted for good.
        assert!(store.delete_device(&old.id));
        assert_eq!(store.devices.len(), 1);
        assert!(!store.delete_device(&old.id), "already gone");
    }

    #[test]
    fn empty_phone_id_is_rejected() {
        let path = temp_store_path("emptyphoneid");
        let mut store = Store::load(&path, "Test-PC").unwrap();
        assert!(store
            .upsert_paired_device("Pixel", &[6u8; 32], Some(""))
            .is_err());
        assert!(store
            .upsert_paired_device("Pixel", &[6u8; 32], Some("   "))
            .is_err());
        assert!(store.devices.is_empty());
        assert!(store
            .upsert_paired_device("Pixel", &[6u8; 32], Some("phone-1"))
            .is_ok());
    }

    #[test]
    fn revoke_blocks_known_check_and_repair_unrevokes() {
        let path = temp_store_path("revoke");
        let mut store = Store::load(&path, "Test-PC").unwrap();
        let dev = store
            .upsert_paired_device("Pixel", &[2u8; 32], None)
            .unwrap();
        assert!(store.is_known_active(&[2u8; 32]));
        assert!(store.revoke(&dev.id));
        assert!(!store.is_known_active(&[2u8; 32]));
        store
            .upsert_paired_device("Pixel", &[2u8; 32], None)
            .unwrap();
        assert!(store.is_known_active(&[2u8; 32]));
        assert_eq!(store.devices.len(), 1, "re-pair updates, not duplicates");
    }
}
