//! Settings schema and sync merge.

use serde::{Deserialize, Serialize};

pub const SETTINGS_SCHEMA_VERSION: u32 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Theme {
    #[default]
    Dark,
    Light,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Language {
    #[default]
    En,
    Bn,
    Hi,
    Ur,
    Ar,
    Es,
    Fr,
    De,
    Pt,
    Ru,
    Zh,
    Ja,
    Ko,
    Id,
    Tr,
}

impl Language {
    pub fn code(&self) -> &'static str {
        match self {
            Language::En => "en",
            Language::Bn => "bn",
            Language::Hi => "hi",
            Language::Ur => "ur",
            Language::Ar => "ar",
            Language::Es => "es",
            Language::Fr => "fr",
            Language::De => "de",
            Language::Pt => "pt",
            Language::Ru => "ru",
            Language::Zh => "zh",
            Language::Ja => "ja",
            Language::Ko => "ko",
            Language::Id => "id",
            Language::Tr => "tr",
        }
    }
    pub fn is_rtl(&self) -> bool {
        matches!(self, Language::Ar | Language::Ur)
    }
    pub const ALL: [Language; 15] = [
        Language::En,
        Language::Bn,
        Language::Hi,
        Language::Ur,
        Language::Ar,
        Language::Es,
        Language::Fr,
        Language::De,
        Language::Pt,
        Language::Ru,
        Language::Zh,
        Language::Ja,
        Language::Ko,
        Language::Id,
        Language::Tr,
    ];
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum KeyboardMode {
    #[default]
    Live,
    Compose,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum NewlineBehavior {
    #[default]
    Enter,
    ShiftEnter,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum NcStrength {
    Low,
    #[default]
    Medium,
    High,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum AudioCodec {
    #[default]
    Opus,
    Pcm,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
pub enum Resolution {
    #[serde(rename = "480p")]
    P480,
    #[default]
    #[serde(rename = "720p")]
    P720,
    #[serde(rename = "1080p")]
    P1080,
    #[serde(rename = "1440p")]
    P1440,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum CameraFacing {
    #[default]
    Front,
    Back,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ConnectionKind {
    Wifi,
    Usb,
    Bluetooth,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum UpdatedBy {
    #[default]
    Desktop,
    Android,
}

fn default_true() -> bool {
    true
}
fn default_fps() -> u16 {
    30
}
fn default_priority() -> Vec<ConnectionKind> {
    vec![
        ConnectionKind::Wifi,
        ConnectionKind::Usb,
        ConnectionKind::Bluetooth,
    ]
}
fn default_preset() -> String {
    "flat".to_string()
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct MicrophoneSettings {
    #[serde(default = "default_true")]
    pub noise_cancellation: bool,
    pub nc_strength: NcStrength,
    pub gain_db: f32,
    pub muted: bool,
    pub codec: AudioCodec,
    pub wpm_enabled: bool,
}

impl Default for MicrophoneSettings {
    fn default() -> Self {
        Self {
            noise_cancellation: true,
            nc_strength: NcStrength::Medium,
            gain_db: 0.0,
            muted: false,
            codec: AudioCodec::Opus,
            wpm_enabled: false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct WebcamSettings {
    pub resolution: Resolution,
    #[serde(default = "default_fps")]
    pub fps: u16,
    pub camera: CameraFacing,
}

impl Default for WebcamSettings {
    fn default() -> Self {
        Self {
            resolution: Resolution::P720,
            fps: 30,
            camera: CameraFacing::Front,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub schema_version: u32,
    // Device-only: each device keeps its own theme; sync never overwrites
    // it (see merge_remote_at), and changing it does not bump the shared
    // stamp. The field stays in the payload so old/new versions round-trip.
    pub theme: Theme,
    // Shared (sync)
    pub language: Language,
    #[serde(default = "default_true")]
    pub auto_reconnect: bool,
    #[serde(default = "default_true")]
    pub notifications: bool,
    pub keyboard_mode: KeyboardMode,
    pub keyboard_paste_long_text: bool,
    pub newline_behavior: NewlineBehavior,
    pub microphone: MicrophoneSettings,
    pub webcam: WebcamSettings,
    #[serde(default = "default_priority")]
    pub connection_priority: Vec<ConnectionKind>,
    // Device-only (never overwritten by sync)
    #[serde(default = "default_true")]
    pub haptic_feedback: bool, // Android
    pub start_with_windows: bool, // desktop
    #[serde(default = "default_true")]
    pub minimize_to_tray: bool, // desktop
    pub launch_minimized: bool,   // desktop
    pub keyboard_per_app_enabled: bool, // desktop
    #[serde(default = "default_preset")]
    pub active_mic_preset_id: String, // desktop EQ
    #[serde(default = "default_preset")]
    pub active_speaker_preset_id: String, // desktop EQ
    /// Advanced (desktop): show connection diagnostics (Bluetooth radio /
    /// listener state and error, adb path and devices). Device-only.
    #[serde(default)]
    pub debug_mode: bool,
    /// Advanced (desktop): explicit adb executable path. Empty = bundled
    /// adb first, then the user's platform-tools, then PATH.
    #[serde(default)]
    pub adb_path: String,
    // Sync metadata
    pub updated_at: i64,
    /// Last shared-field change; None in old files (falls back to
    /// updated_at).
    #[serde(default)]
    pub shared_updated_at: Option<i64>,
    pub updated_by: UpdatedBy,
    /// Unknown fields from a newer app version: kept, not deleted on sync.
    #[serde(flatten)]
    pub extra: serde_json::Map<String, serde_json::Value>,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            schema_version: SETTINGS_SCHEMA_VERSION,
            theme: Theme::Dark,
            language: Language::En,
            auto_reconnect: true,
            notifications: true,
            keyboard_mode: KeyboardMode::Live,
            keyboard_paste_long_text: false,
            newline_behavior: NewlineBehavior::Enter,
            microphone: MicrophoneSettings::default(),
            webcam: WebcamSettings::default(),
            connection_priority: default_priority(),
            haptic_feedback: true,
            start_with_windows: false,
            minimize_to_tray: true,
            launch_minimized: false,
            keyboard_per_app_enabled: false,
            active_mic_preset_id: default_preset(),
            active_speaker_preset_id: default_preset(),
            debug_mode: false,
            adb_path: String::new(),
            updated_at: 0,
            shared_updated_at: None,
            updated_by: UpdatedBy::Desktop,
            extra: serde_json::Map::new(),
        }
    }
}

impl Settings {
    pub fn effective_shared_updated_at(&self) -> i64 {
        self.shared_updated_at.unwrap_or(self.updated_at)
    }

    /// Stamp a shared-field change (sync ordering uses this).
    pub fn touch_shared(&mut self, now: i64) {
        self.updated_at = now;
        self.shared_updated_at = Some(now);
    }

    /// Stamp a device-only change: updated_at moves, shared stamp does not.
    pub fn touch_device(&mut self, now: i64) {
        if self.shared_updated_at.is_none() {
            self.shared_updated_at = Some(self.updated_at);
        }
        self.updated_at = now;
    }

    /// True when every shared (syncing) field matches `other`.
    pub fn shared_fields_equal(&self, other: &Settings) -> bool {
        // Theme is device-only, deliberately not compared here.
        self.language == other.language
            && self.auto_reconnect == other.auto_reconnect
            && self.notifications == other.notifications
            && self.keyboard_mode == other.keyboard_mode
            && self.keyboard_paste_long_text == other.keyboard_paste_long_text
            && self.newline_behavior == other.newline_behavior
            && self.microphone == other.microphone
            && self.webcam == other.webcam
            && self.connection_priority == other.connection_priority
    }

    /// Clamp/repair values that arrived from the wire or an old file.
    pub fn sanitize(&mut self) {
        self.sanitize_at(crate::protocol::now_ms());
    }

    pub fn sanitize_at(&mut self, now: i64) {
        if self.updated_at > now {
            self.updated_at = now;
        }
        if let Some(shared) = self.shared_updated_at {
            if shared > now {
                self.shared_updated_at = Some(now);
            }
        }
        self.microphone.gain_db = self.microphone.gain_db.clamp(-12.0, 24.0);
        self.adb_path = self.adb_path.trim().chars().take(512).collect();
        if !matches!(self.webcam.fps, 25 | 30 | 60) {
            self.webcam.fps = 30;
        }
        // Connection_priority must contain each kind exactly once.
        let mut seen = Vec::new();
        for kind in self.connection_priority.drain(..) {
            if !seen.contains(&kind) {
                seen.push(kind);
            }
        }
        for kind in default_priority() {
            if !seen.contains(&kind) {
                seen.push(kind);
            }
        }
        self.connection_priority = seen;
    }

    /// Merge a remote settings snapshot into `self` (local).
    pub fn merge_remote(&mut self, remote: &Settings) -> bool {
        self.merge_remote_at(remote, crate::protocol::now_ms())
    }

    pub fn merge_remote_at(&mut self, remote: &Settings, now: i64) -> bool {
        let before = self.clone();
        let remote_shared = remote.effective_shared_updated_at().min(now);
        if remote_shared > self.effective_shared_updated_at() {
            let mut merged = remote.clone();
            merged.shared_updated_at = Some(remote_shared);
            merged.updated_at = self.updated_at.max(remote.updated_at.min(now));
            // Device-only fields stay local, whatever the remote sent.
            merged.theme = self.theme;
            merged.haptic_feedback = self.haptic_feedback;
            merged.start_with_windows = self.start_with_windows;
            merged.minimize_to_tray = self.minimize_to_tray;
            merged.launch_minimized = self.launch_minimized;
            merged.keyboard_per_app_enabled = self.keyboard_per_app_enabled;
            merged.active_mic_preset_id = self.active_mic_preset_id.clone();
            merged.active_speaker_preset_id = self.active_speaker_preset_id.clone();
            merged.debug_mode = self.debug_mode;
            merged.adb_path = self.adb_path.clone();
            // Preserve unknown fields from both sides; remote wins per key.
            let mut extra = self.extra.clone();
            for (k, v) in &remote.extra {
                extra.insert(k.clone(), v.clone());
            }
            merged.extra = extra;
            merged.schema_version = SETTINGS_SCHEMA_VERSION;
            merged.sanitize_at(now);
            *self = merged;
        }
        *self != before
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_match_schema() {
        let s = Settings::default();
        assert_eq!(s.theme, Theme::Dark);
        assert_eq!(s.webcam.resolution, Resolution::P720);
        assert_eq!(s.webcam.fps, 30);
        assert_eq!(s.webcam.camera, CameraFacing::Front);
        assert!(!s.keyboard_paste_long_text);
        assert_eq!(
            s.connection_priority,
            vec![
                ConnectionKind::Wifi,
                ConnectionKind::Usb,
                ConnectionKind::Bluetooth
            ]
        );
        assert_eq!(Language::ALL.len(), 15);
        assert!(Language::Ar.is_rtl() && Language::Ur.is_rtl() && !Language::Bn.is_rtl());
    }

    #[test]
    fn sync_merge_newer_wins_shared_device_only_untouched() {
        let mut local = Settings {
            updated_at: 100,
            start_with_windows: true,
            minimize_to_tray: false,
            active_mic_preset_id: "podcast".into(),
            haptic_feedback: false,
            ..Default::default()
        };
        let remote = Settings {
            updated_at: 200,
            updated_by: UpdatedBy::Android,
            theme: Theme::Light,
            language: Language::Bn,
            // Remote tries (or innocently carries) device-only values
            start_with_windows: false,
            minimize_to_tray: true,
            active_mic_preset_id: "flat".into(),
            haptic_feedback: true,
            ..Default::default()
        };
        assert!(local.merge_remote(&remote));
        // Theme is device-only: the phone's light theme must not flip the
        // desktop, while shared fields (language) still sync.
        assert_eq!(local.theme, Theme::Dark);
        assert_eq!(local.language, Language::Bn);
        assert_eq!(local.updated_at, 200);
        // Device-only intact
        assert!(local.start_with_windows);
        assert!(!local.minimize_to_tray);
        assert_eq!(local.active_mic_preset_id, "podcast");
        assert!(!local.haptic_feedback);
    }

    #[test]
    fn theme_is_device_only_and_never_syncs() {
        // Newer remote with the opposite theme: shared fields follow the
        // remote, the local theme stays — in both directions.
        let mut desktop = Settings {
            theme: Theme::Dark,
            updated_at: 100,
            shared_updated_at: Some(100),
            ..Default::default()
        };
        let phone = Settings {
            theme: Theme::Light,
            language: Language::Bn,
            updated_at: 200,
            shared_updated_at: Some(200),
            updated_by: UpdatedBy::Android,
            ..Default::default()
        };
        assert!(desktop.merge_remote(&phone));
        assert_eq!(desktop.theme, Theme::Dark);
        assert_eq!(desktop.language, Language::Bn);

        let mut phone_local = phone.clone();
        let desktop_newer = Settings {
            theme: Theme::Dark,
            language: Language::En,
            updated_at: 300,
            shared_updated_at: Some(300),
            ..Default::default()
        };
        assert!(phone_local.merge_remote(&desktop_newer));
        assert_eq!(phone_local.theme, Theme::Light);
        assert_eq!(phone_local.language, Language::En);

        // A theme-only difference is not a shared change, so it must not
        // count towards bumping the shared stamp.
        let dark = Settings::default();
        let light = Settings {
            theme: Theme::Light,
            ..Default::default()
        };
        assert!(dark.shared_fields_equal(&light));
    }

    #[test]
    fn sync_merge_older_remote_ignored() {
        let mut local = Settings {
            updated_at: 300,
            theme: Theme::Light,
            ..Default::default()
        };
        let remote = Settings {
            updated_at: 200,
            theme: Theme::Dark,
            ..Default::default()
        };
        assert!(!local.merge_remote(&remote));
        assert_eq!(local.theme, Theme::Light);
    }

    #[test]
    fn unknown_fields_survive_round_trip_and_merge() {
        let json = r#"{"schema_version":1,"theme":"light","updated_at":500,
                       "future_field":{"x":1}}"#;
        let remote: Settings = serde_json::from_str(json).unwrap();
        let mut local = Settings::default();
        local.merge_remote(&remote);
        let out = serde_json::to_value(&local).unwrap();
        assert_eq!(out["future_field"]["x"], 1);
    }

    #[test]
    fn advanced_desktop_fields_are_device_only() {
        // Debug mode and the adb path belong to this PC: a newer phone
        // snapshot must never flip them, and they are not shared fields.
        let mut local = Settings {
            updated_at: 100,
            debug_mode: true,
            adb_path: "C:\\tools\\adb.exe".into(),
            ..Default::default()
        };
        let remote = Settings {
            updated_at: 200,
            language: Language::Bn,
            debug_mode: false,
            adb_path: String::new(),
            ..Default::default()
        };
        assert!(local.merge_remote(&remote));
        assert!(local.debug_mode);
        assert_eq!(local.adb_path, "C:\\tools\\adb.exe");
        let mut changed = Settings::default();
        changed.debug_mode = true;
        assert!(changed.shared_fields_equal(&Settings::default()));
        // Old settings files without the fields still load.
        let old: Settings = serde_json::from_str(r#"{"schema_version":1,"updated_at":5}"#).unwrap();
        assert!(!old.debug_mode);
        assert!(old.adb_path.is_empty());
    }

    #[test]
    fn sanitize_clamps_gain_and_fps() {
        let mut s = Settings::default();
        s.microphone.gain_db = 99.0;
        s.webcam.fps = 24;
        s.connection_priority = vec![ConnectionKind::Usb, ConnectionKind::Usb];
        s.sanitize();
        assert_eq!(s.microphone.gain_db, 24.0);
        assert_eq!(s.webcam.fps, 30);
        assert_eq!(s.connection_priority.len(), 3);
        assert_eq!(s.connection_priority[0], ConnectionKind::Usb);
    }
}
