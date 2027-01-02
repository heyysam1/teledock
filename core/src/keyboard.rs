//! Desktop keyboard receiver: one phone at a time, feature on/off, per-app
//! rule, ordered injection through a queue, ack after the text is actually
//! injected.

use crate::error::{CoreError, Result};
use crate::grapheme::{apply_edit, chunk_text, grapheme_count};
use crate::protocol::{
    EditPayload, Envelope, KeyKind, KeyPayload, MessageType, TextInsertPayload, MAX_TEXT_GRAPHEMES,
};
use crate::settings::NewlineBehavior;
use std::collections::HashMap;
use std::sync::mpsc;
use std::sync::{Arc, Mutex};

/// Error codes sent to the phone in `error` envelopes.
pub mod codes {
    pub const KEYBOARD_OFF: &str = "keyboard_off";
    pub const KEYBOARD_BUSY: &str = "keyboard_busy";
    pub const KEYBOARD_BLOCKED_APP: &str = "keyboard_blocked_app";
    pub const INJECT_FAILED: &str = "inject_failed";
    pub const ELEVATED_WINDOW: &str = "elevated_window";
    pub const BAD_KEYBOARD_MESSAGE: &str = "bad_keyboard_message";
    /// Keyboard message arrived without an explicit claim (never claimed, or
    /// already released): it must not auto-claim.
    pub const KEYBOARD_NOT_CLAIMED: &str = "keyboard_not_claimed";
    /// Part of the edit was injected before the failure; the mirror reflects
    /// exactly the applied part and the phone must resync.
    pub const INJECT_FAILED_PARTIAL: &str = "inject_failed_partial";
}

/// Why an injection failed, in terms the UI can act on.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InjectError {
    /// Foreground window runs elevated; UIPI blocks SendInput.
    ElevatedWindow,
    /// SendInput inserted fewer events than asked, or another failure.
    Failed(String),
    /// Part of the request was already applied before the failure.
    Partial {
        message: String,
        applied_text: String,
        applied_keys: u32,
    },
}

/// How much of one keyboard message was applied before a failure.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct AppliedInfo {
    pub backspaces: u32,
    pub text: String,
    pub keys: u32,
}

impl AppliedInfo {
    pub fn is_empty(&self) -> bool {
        self.backspaces == 0 && self.text.is_empty() && self.keys == 0
    }
}

impl InjectError {
    pub fn code(&self) -> &'static str {
        match self {
            InjectError::ElevatedWindow => codes::ELEVATED_WINDOW,
            InjectError::Failed(_) => codes::INJECT_FAILED,
            InjectError::Partial { .. } => codes::INJECT_FAILED_PARTIAL,
        }
    }
}

impl std::fmt::Display for InjectError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            InjectError::ElevatedWindow => {
                write!(f, "the focused window runs as administrator")
            }
            InjectError::Failed(why) => write!(f, "text injection failed: {why}"),
            InjectError::Partial { message, .. } => {
                write!(f, "text injection partly failed: {message}")
            }
        }
    }
}

/// Options the settings decide per injection.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct InjectOptions {
    pub newline: NewlineBehavior,
    /// Paste long text via clipboard instead of typing it.
    pub paste_long_text: bool,
}

impl Default for InjectOptions {
    fn default() -> Self {
        Self {
            newline: NewlineBehavior::Enter,
            paste_long_text: false,
        }
    }
}

/// One indivisible injection unit (one char incl. its surrogate pair, one
/// key chord) plus what it contributes when it lands, so a mid-batch
/// failure can report the exact applied prefix / key count.
pub(crate) struct InjectGroup<T> {
    pub(crate) inputs: Vec<T>,
    pub(crate) applied_text: String,
    pub(crate) applied_keys: u32,
}

/// Accumulates whole groups and flushes before a group would cross the
/// batch cap, so a surrogate pair is never split across OS input calls.
/// Platform-independent (the sender is injected) so the applied-part
/// accounting is unit-testable off Windows, where the real sender lives.
pub(crate) type InjectBatchSender<'a, T> =
    &'a mut dyn FnMut(&[T]) -> std::result::Result<(), (InjectError, usize)>;

pub(crate) struct InjectBatcher<T> {
    groups: Vec<InjectGroup<T>>,
    event_count: usize,
    applied_text: String,
    applied_keys: u32,
}

impl<T: Copy> InjectBatcher<T> {
    pub(crate) fn new() -> Self {
        Self {
            groups: Vec::new(),
            event_count: 0,
            applied_text: String::new(),
            applied_keys: 0,
        }
    }

    pub(crate) fn push_group(
        &mut self,
        group: InjectGroup<T>,
        send: InjectBatchSender<'_, T>,
    ) -> std::result::Result<(), InjectError> {
        if !self.groups.is_empty() && self.event_count + group.inputs.len() > 512 {
            self.flush(send)?;
        }
        self.event_count += group.inputs.len();
        self.groups.push(group);
        Ok(())
    }

    pub(crate) fn flush(
        &mut self,
        send: InjectBatchSender<'_, T>,
    ) -> std::result::Result<(), InjectError> {
        if self.groups.is_empty() {
            return Ok(());
        }
        let inputs: Vec<T> = self
            .groups
            .iter()
            .flat_map(|g| g.inputs.iter().copied())
            .collect();
        match send(&inputs) {
            Ok(()) => {
                for group in self.groups.drain(..) {
                    self.applied_text.push_str(&group.applied_text);
                    self.applied_keys += group.applied_keys;
                }
                self.event_count = 0;
                Ok(())
            }
            Err((e, sent)) => {
                // Groups whose first event was inserted count as landed (a
                // unicode key-down types the char); only wholly-unstarted
                // groups are safe to resend.
                let mut offset = 0usize;
                for group in self.groups.drain(..) {
                    if offset < sent {
                        self.applied_text.push_str(&group.applied_text);
                        self.applied_keys += group.applied_keys;
                    }
                    offset += group.inputs.len();
                }
                self.event_count = 0;
                // The applied totals accumulate across every earlier
                // successful flush of this batcher, not just this batch:
                // if anything already landed, the failure is Partial even
                // when this flush inserted nothing at all, otherwise the
                // caller would resend text/keys that are already on the PC.
                if self.applied_text.is_empty() && self.applied_keys == 0 {
                    Err(e)
                } else {
                    Err(InjectError::Partial {
                        message: e.to_string(),
                        applied_text: std::mem::take(&mut self.applied_text),
                        applied_keys: std::mem::take(&mut self.applied_keys),
                    })
                }
            }
        }
    }
}

/// Text at or above this many graphemes counts as "long" for the clipboard-
/// paste option.
pub const PASTE_THRESHOLD_GRAPHEMES: usize = MAX_TEXT_GRAPHEMES;

/// The platform text injector. `insert_text` receives one chunk (<= ~2000
/// graphemes, no chunking left to do) and must handle embedded newlines/tabs
/// according to `options.newline`.
pub trait TextInjector: Send {
    fn insert_text(
        &mut self,
        text: &str,
        options: InjectOptions,
    ) -> std::result::Result<(), InjectError>;
    fn key(
        &mut self,
        key: KeyKind,
        count: u32,
        options: InjectOptions,
    ) -> std::result::Result<(), InjectError>;
    /// One Live edit as a single injection unit: `backspaces` deletions
    /// then `text` (one chunk, like `insert_text`). Platforms that can
    /// must send both in one input batch, so the receiving app never
    /// renders the delete-only intermediate state between a separate
    /// backspace batch and text batch (that intermediate render is what
    /// glitched/duplicated text in other apps while the desktop mirror,
    /// which applies the whole edit at once, looked perfect). On failure
    /// after part landed, report `Partial` with `applied_keys` = the
    /// backspaces that landed and `applied_text` = the text prefix.
    fn edit(
        &mut self,
        backspaces: u32,
        text: &str,
        options: InjectOptions,
    ) -> std::result::Result<(), InjectError> {
        if backspaces > 0 {
            self.key(KeyKind::Backspace, backspaces, options)?;
        }
        if text.is_empty() {
            return Ok(());
        }
        match self.insert_text(text, options) {
            Ok(()) => Ok(()),
            Err(InjectError::Partial {
                message,
                applied_text,
                ..
            }) if backspaces > 0 => Err(InjectError::Partial {
                message,
                applied_text,
                applied_keys: backspaces,
            }),
            Err(e) if backspaces > 0 => Err(InjectError::Partial {
                message: e.to_string(),
                applied_text: String::new(),
                applied_keys: backspaces,
            }),
            Err(e) => Err(e),
        }
    }
    /// Clipboard paste path (only called when the setting is on): save
    /// current clipboard text, set `text`, send Ctrl+V, restore.
    fn paste_text(
        &mut self,
        _text: &str,
        _options: InjectOptions,
    ) -> std::result::Result<(), InjectError> {
        Err(InjectError::Failed("clipboard paste unavailable".into()))
    }
    /// Foreground app executable name (e.g. "notepad.exe") for the per-app
    /// rule, when the platform can tell.
    fn foreground_app(&self) -> Option<String> {
        None
    }
}

/// Insert possibly-long text: chunk at ~2000 graphemes and type, or paste
/// once when the setting allows and the text is long.
pub fn insert_long_text<I: TextInjector>(
    injector: &mut I,
    text: &str,
    options: InjectOptions,
) -> std::result::Result<(), InjectError> {
    insert_long_text_partial(injector, text, options).map_err(|(e, _)| e)
}

/// Like [`insert_long_text`], but on failure also returns the text prefix
/// that was actually injected, so mirror/baseline can stay consistent with
/// the PC field instead of silently diverging.
pub fn insert_long_text_partial<I: TextInjector>(
    injector: &mut I,
    text: &str,
    options: InjectOptions,
) -> std::result::Result<(), (InjectError, String)> {
    if options.paste_long_text && grapheme_count(text) >= PASTE_THRESHOLD_GRAPHEMES {
        match injector.paste_text(text, options) {
            Ok(()) => return Ok(()),
            Err(InjectError::ElevatedWindow) => {
                return Err((InjectError::ElevatedWindow, String::new()))
            }
            Err(e @ InjectError::Partial { .. }) => {
                // The paste may already have landed; typing the whole text
                // now would duplicate it.
                let applied = match &e {
                    InjectError::Partial { applied_text, .. } => applied_text.clone(),
                    _ => String::new(),
                };
                return Err((e, applied));
            }
            Err(_) => { /* paste refused before landing: typing */ }
        }
    }
    let mut applied = String::new();
    for chunk in chunk_text(text, MAX_TEXT_GRAPHEMES) {
        match injector.insert_text(&chunk, options) {
            Ok(()) => applied.push_str(&chunk),
            Err(e) => {
                // A failure inside one chunk still reports the exact prefix
                // of that chunk that landed.
                if let InjectError::Partial { applied_text, .. } = &e {
                    applied.push_str(applied_text);
                }
                return Err((e, applied));
            }
        }
    }
    Ok(())
}

/// Records every injection instead of touching the OS.
#[derive(Debug, Default, Clone)]
pub struct MockInjector {
    pub events: Vec<MockEvent>,
    /// Simulated PC text field content (cursor at end).
    pub field: String,
    pub fail_next: Option<InjectError>,
    /// Fail the Nth next injection call (1-based), for partial tests.
    pub fail_on_call: Option<(usize, InjectError)>,
    /// Apply only the first N edit units / keys of the next call, then
    /// fail with Partial (mid-injection failure tests).
    pub partial_next: Option<usize>,
    pub foreground: Option<String>,
    /// Simulated clipboard for the paste path.
    pub clipboard: Option<String>,
    pub paste_count: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MockEvent {
    Text(String),
    Key(KeyKind, u32),
    /// One single-batch edit: backspaces + text together.
    Edit(u32, String),
    Paste(String),
}

impl MockInjector {
    pub fn new() -> Self {
        Self::default()
    }
    fn check_fail(&mut self) -> std::result::Result<(), InjectError> {
        if let Some(e) = self.fail_next.take() {
            return Err(e);
        }
        if let Some((n, e)) = &mut self.fail_on_call {
            if *n <= 1 {
                let e = e.clone();
                self.fail_on_call = None;
                return Err(e);
            }
            *n -= 1;
        }
        Ok(())
    }
}

impl TextInjector for MockInjector {
    fn insert_text(
        &mut self,
        text: &str,
        _options: InjectOptions,
    ) -> std::result::Result<(), InjectError> {
        self.check_fail()?;
        if let Some(n) = self.partial_next.take() {
            let applied: String = crate::grapheme::edit_units(text)
                .into_iter()
                .take(n)
                .collect();
            self.events.push(MockEvent::Text(applied.clone()));
            self.field.push_str(&applied);
            return Err(InjectError::Partial {
                message: "mock partial insert".into(),
                applied_text: applied,
                applied_keys: 0,
            });
        }
        self.events.push(MockEvent::Text(text.to_string()));
        self.field.push_str(text);
        Ok(())
    }
    fn key(
        &mut self,
        key: KeyKind,
        count: u32,
        options: InjectOptions,
    ) -> std::result::Result<(), InjectError> {
        self.check_fail()?;
        let apply_count = match self.partial_next.take() {
            Some(n) => (n as u32).min(count),
            None => count,
        };
        self.events.push(MockEvent::Key(key, apply_count));
        for _ in 0..apply_count {
            match key {
                KeyKind::Backspace => apply_edit(&mut self.field, 1, ""),
                KeyKind::Enter => self.field.push('\n'),
                KeyKind::Tab => self.field.push('\t'),
            }
        }
        let _ = options;
        if apply_count < count {
            return Err(InjectError::Partial {
                message: "mock partial key".into(),
                applied_text: String::new(),
                applied_keys: apply_count,
            });
        }
        Ok(())
    }
    fn edit(
        &mut self,
        backspaces: u32,
        text: &str,
        _options: InjectOptions,
    ) -> std::result::Result<(), InjectError> {
        self.check_fail()?;
        if let Some(n) = self.partial_next.take() {
            // partial_next counts units in landing order: backspaces
            // first, then text edit units.
            let applied_backspaces = (n as u32).min(backspaces);
            let applied_text: String = crate::grapheme::edit_units(text)
                .into_iter()
                .take(n.saturating_sub(applied_backspaces as usize))
                .collect();
            self.events
                .push(MockEvent::Edit(applied_backspaces, applied_text.clone()));
            apply_edit(&mut self.field, applied_backspaces, &applied_text);
            return Err(InjectError::Partial {
                message: "mock partial edit".into(),
                applied_text,
                applied_keys: applied_backspaces,
            });
        }
        self.events
            .push(MockEvent::Edit(backspaces, text.to_string()));
        apply_edit(&mut self.field, backspaces, text);
        Ok(())
    }
    fn paste_text(
        &mut self,
        text: &str,
        _options: InjectOptions,
    ) -> std::result::Result<(), InjectError> {
        self.check_fail()?;
        // Model save -> set -> Ctrl+V -> restore.
        let saved = self.clipboard.clone();
        self.clipboard = Some(text.to_string());
        self.events.push(MockEvent::Paste(text.to_string()));
        self.field.push_str(text);
        self.paste_count += 1;
        self.clipboard = saved;
        Ok(())
    }
    fn foreground_app(&self) -> Option<String> {
        self.foreground.clone()
    }
}

/// Per-message context the desktop supplies: who sent it, whether the
/// keyboard feature is on for that device, and the current settings.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LiveCheck {
    pub feature_on: bool,
    pub revoked: bool,
}

#[derive(Clone)]
pub struct KeyboardContext {
    pub device_id: String,
    /// Originating session (conn id); acks/errors go only to it.
    pub session_id: u64,
    pub feature_on: bool,
    /// Evaluated by the receiver at injection time when present.
    pub live_check: Option<Arc<dyn Fn(&str) -> LiveCheck + Send + Sync>>,
    pub options: InjectOptions,
    /// Master per-app rule switch (settings.keyboard_per_app_enabled).
    pub per_app_enabled: bool,
    /// Exe name (lowercase) -> allowed. Missing = allowed (schema:
    /// keyboard_allowed null means always allowed; only an explicit false
    /// blocks).
    pub app_rules: HashMap<String, bool>,
}

impl KeyboardContext {
    pub fn new(device_id: &str) -> Self {
        Self {
            device_id: device_id.to_string(),
            session_id: 0,
            feature_on: true,
            live_check: None,
            options: InjectOptions::default(),
            per_app_enabled: false,
            app_rules: HashMap::new(),
        }
    }
}

/// What the receiver decided; the session loop turns it into wire messages
/// (ack / error) and UI events.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum KeyboardOutcome {
    /// Injected; ack this seq.
    Applied { seq: u64 },
    /// Rejected; send error{code} and do not ack. `applied` is the part that
    /// already landed (partial injection), so the phone resyncs only the
    /// remainder.
    Rejected {
        seq: u64,
        code: &'static str,
        message: String,
        applied: AppliedInfo,
    },
    /// Claim barrier processed in wire order; confirm with
    /// feature_state{on:true} to the claiming session.
    Claimed,
    /// Claim barrier rejected (feature off / another phone owns the
    /// keyboard); send error{code} with no seq to that session.
    ClaimRejected { code: &'static str, message: String },
    /// Release barrier processed in wire order. No wire reply; the desktop
    /// just refreshes its UI state.
    Released,
    /// Not a keyboard message.
    Ignored,
}

/// Shared keyboard state across sessions: the one-phone claim and the Live
/// Input mirror.
#[derive(Clone, Default)]
pub struct KeyboardHub {
    inner: Arc<Mutex<HubInner>>,
}

#[derive(Default)]
struct HubInner {
    /// Device id currently owning the keyboard, if any.
    owner: Option<String>,
    /// Session (conn id) that claimed for the owner; 0 = unknown / desktop-
    /// forced.
    owner_session: u64,
    /// Owner whose last message failed mid-injection (or was blocked after
    /// earlier diffs assumed it landed): further queued messages from it are
    /// rejected until it explicitly re-claims.
    resync_required_for: Option<String>,
    /// Mirror of the live text for the desktop box (capped).
    mirror: String,
    /// The cap cut the mirror's head, so it no longer equals the phone
    /// box: desktop edits derived from it (selection delete, paste) must
    /// be refused, or they would truncate the phone box. Clear All (empty
    /// replacement) stays safe.
    mirror_capped: bool,
    /// Live desktop box edit: the mirror already shows the replacement,
    /// but the phone's next Live diff is still computed from this old
    /// text (the diff is held until the next phone edit, since Tele Dock
    /// is foreground while the desktop box is used). That first diff must
    /// be applied to the shadow, not the replacement, or it would delete
    /// twice. Kept across repeated desktop edits; cleared when consumed,
    /// on mode change, or when a new session claims (phone re-baselined).
    mirror_shadow: Option<String>,
    mirror_shadow_session: u64,
    last_error_code: Option<&'static str>,
}

const MIRROR_CAP_GRAPHEMES: usize = 4000;

impl KeyboardHub {
    pub fn new() -> Self {
        Self::default()
    }

    /// Claim the keyboard for a device. Ok if it already owns it or the
    /// keyboard is free; Err(owner) when another phone holds it.
    pub fn claim(&self, device_id: &str) -> std::result::Result<(), String> {
        self.claim_session(device_id, 0)
    }

    /// Claim for one session of a device. Same-device re-claim from a newer
    /// session (reconnect) takes over the session stamp, so the old session's
    /// late release cannot drop this claim.
    pub fn claim_session(
        &self,
        device_id: &str,
        session_id: u64,
    ) -> std::result::Result<(), String> {
        let mut inner = self.inner.lock().unwrap();
        // A claim from a newer session means the phone reconnected and
        // re-baselined to its box: a held desktop-edit diff will never
        // come, so the mirror shadow is stale. Same-session re-claim
        // (keyboard screen reopened) keeps it.
        let claim_succeeds = match &inner.owner {
            None => true,
            Some(owner) => owner == device_id,
        };
        if claim_succeeds
            && session_id != 0
            && inner.mirror_shadow.is_some()
            && inner.mirror_shadow_session != session_id
        {
            inner.mirror_shadow = None;
        }
        match &inner.owner {
            None => {
                inner.owner = Some(device_id.to_string());
                inner.owner_session = session_id;
                inner.last_error_code = None;
                if inner.resync_required_for.as_deref() == Some(device_id) {
                    inner.resync_required_for = None;
                }
                Ok(())
            }
            Some(owner) if owner == device_id => {
                if session_id != 0 {
                    inner.owner_session = session_id;
                }
                if inner.resync_required_for.as_deref() == Some(device_id) {
                    inner.resync_required_for = None;
                }
                Ok(())
            }
            Some(owner) => Err(owner.clone()),
        }
    }

    pub fn is_owner(&self, device_id: &str) -> bool {
        self.inner.lock().unwrap().owner.as_deref() == Some(device_id)
    }

    pub fn resync_required(&self, device_id: &str) -> bool {
        self.inner.lock().unwrap().resync_required_for.as_deref() == Some(device_id)
    }

    fn mark_resync_required(&self, device_id: &str) {
        let mut inner = self.inner.lock().unwrap();
        if inner.owner.as_deref() == Some(device_id) {
            inner.resync_required_for = Some(device_id.to_string());
        }
    }

    pub fn release(&self, device_id: &str) {
        self.release_session(device_id, 0);
    }

    /// Release the claim, but only for the session that holds it.
    pub fn release_session(&self, device_id: &str, session_id: u64) {
        let mut inner = self.inner.lock().unwrap();
        if inner.owner.as_deref() != Some(device_id) {
            return;
        }
        if session_id != 0 && inner.owner_session != 0 && inner.owner_session != session_id {
            return;
        }
        inner.owner = None;
        inner.owner_session = 0;
        if inner.resync_required_for.as_deref() == Some(device_id) {
            inner.resync_required_for = None;
        }
    }

    pub fn owner(&self) -> Option<String> {
        self.inner.lock().unwrap().owner.clone()
    }

    pub fn mirror(&self) -> String {
        self.inner.lock().unwrap().mirror.clone()
    }

    pub fn mirror_capped(&self) -> bool {
        self.inner.lock().unwrap().mirror_capped
    }

    /// Desktop box edit (Clear All / selection delete / paste): the mirror
    /// takes the replacement text at once; the phone box is set over the
    /// wire and its held Live diff reconciles the target app on the next
    /// phone edit. In Live mode the old mirror becomes the shadow that
    /// diff is applied to (see HubInner::mirror_shadow); in Compose the
    /// box text was never on the PC, so no shadow is owed.
    pub fn set_mirror(&self, text: &str, live: bool) {
        let mut inner = self.inner.lock().unwrap();
        if live {
            if inner.mirror_shadow.is_none() {
                inner.mirror_shadow = Some(inner.mirror.clone());
                inner.mirror_shadow_session = inner.owner_session;
            }
        } else {
            inner.mirror_shadow = None;
        }
        inner.mirror = text.to_string();
        inner.mirror_capped = false;
    }

    /// Mode change re-baselines the phone, so a held diff will never come.
    pub fn clear_mirror_shadow(&self) {
        self.inner.lock().unwrap().mirror_shadow = None;
    }

    pub fn last_error_code(&self) -> Option<&'static str> {
        self.inner.lock().unwrap().last_error_code
    }

    fn set_error(&self, code: Option<&'static str>) {
        self.inner.lock().unwrap().last_error_code = code;
    }

    fn mirror_apply(&self, backspaces: u32, text: &str) {
        let mut inner = self.inner.lock().unwrap();
        if let Some(mut shadow) = inner.mirror_shadow.take() {
            // First diff after a desktop box edit: computed from the old
            // text, so apply it there; the result is the real mirror.
            apply_edit(&mut shadow, backspaces, text);
            inner.mirror = shadow;
        } else {
            apply_edit(&mut inner.mirror, backspaces, text);
        }
        // Cap the mirror: keep the tail (cursor end) only.
        let count = grapheme_count(&inner.mirror);
        if count > MIRROR_CAP_GRAPHEMES {
            let clusters = crate::grapheme::graphemes(&inner.mirror);
            inner.mirror = clusters[count - MIRROR_CAP_GRAPHEMES..].concat();
            inner.mirror_capped = true;
        }
        if inner.mirror.is_empty() {
            inner.mirror_capped = false;
        }
    }

    fn mirror_key(&self, key: KeyKind, count: u32) {
        match key {
            KeyKind::Backspace => self.mirror_apply(count, ""),
            KeyKind::Enter => self.mirror_apply(0, &"\n".repeat(count as usize)),
            KeyKind::Tab => self.mirror_apply(0, &"\t".repeat(count as usize)),
        }
    }
}

/// The receiver: validates and injects keyboard envelopes in the order they
/// are handed to it.
pub struct KeyboardReceiver<I: TextInjector> {
    hub: KeyboardHub,
    injector: I,
}

impl<I: TextInjector> KeyboardReceiver<I> {
    pub fn new(hub: KeyboardHub, injector: I) -> Self {
        Self { hub, injector }
    }

    pub fn hub(&self) -> KeyboardHub {
        self.hub.clone()
    }

    pub fn injector(&self) -> &I {
        &self.injector
    }

    pub fn injector_mut(&mut self) -> &mut I {
        &mut self.injector
    }

    fn reject(
        &self,
        seq: u64,
        device_id: &str,
        code: &'static str,
        message: &str,
        applied: AppliedInfo,
    ) -> KeyboardOutcome {
        self.hub.set_error(Some(code));
        // A message that failed at injection time (or was blocked in the
        // focused app) breaks the diff chain: later queued diffs assume it
        // landed.
        if matches!(
            code,
            codes::INJECT_FAILED
                | codes::INJECT_FAILED_PARTIAL
                | codes::ELEVATED_WINDOW
                | codes::KEYBOARD_BLOCKED_APP
        ) {
            self.hub.mark_resync_required(device_id);
        }
        KeyboardOutcome::Rejected {
            seq,
            code,
            message: message.to_string(),
            applied,
        }
    }

    /// Claim barrier, processed by the queue worker in wire order with the
    /// keyboard messages around it.
    pub fn handle_claim(&mut self, ctx: &KeyboardContext) -> KeyboardOutcome {
        let live = ctx.live_check.as_ref().map(|check| check(&ctx.device_id));
        if live.map(|l| l.revoked).unwrap_or(false)
            || !live.map(|l| l.feature_on).unwrap_or(ctx.feature_on)
        {
            self.hub.set_error(Some(codes::KEYBOARD_OFF));
            return KeyboardOutcome::ClaimRejected {
                code: codes::KEYBOARD_OFF,
                message: "keyboard is off on the PC".into(),
            };
        }
        match self.hub.claim_session(&ctx.device_id, ctx.session_id) {
            Ok(()) => {
                self.hub.set_error(None);
                KeyboardOutcome::Claimed
            }
            Err(_) => {
                self.hub.set_error(Some(codes::KEYBOARD_BUSY));
                KeyboardOutcome::ClaimRejected {
                    code: codes::KEYBOARD_BUSY,
                    message: "another phone is using the keyboard".into(),
                }
            }
        }
    }

    /// Release barrier, in wire order: edits queued before the release still
    /// inject (they were legit when sent); messages after it get not-claimed.
    pub fn handle_release(&mut self, ctx: &KeyboardContext) -> KeyboardOutcome {
        self.hub.release_session(&ctx.device_id, ctx.session_id);
        KeyboardOutcome::Released
    }

    /// Injection-time gate shared by single and coalesced messages:
    /// feature/revocation re-check, one-phone claim, resync state and the
    /// per-app rule. Nothing here depends on which desktop page is open
    /// or where the desktop cursor sits; the keyboard is a background
    /// service and injection goes to whatever app is foreground.
    /// `Some(outcome)` = rejected for `seq`, do not inject.
    fn precheck(&self, seq: u64, ctx: &KeyboardContext) -> Option<KeyboardOutcome> {
        let none = AppliedInfo::default();
        // Re-check at injection time, not submit time.
        let live = ctx.live_check.as_ref().map(|check| check(&ctx.device_id));
        if live.map(|l| l.revoked).unwrap_or(false) {
            return Some(self.reject(
                seq,
                &ctx.device_id,
                codes::KEYBOARD_OFF,
                "device was removed",
                none,
            ));
        }
        if !live.map(|l| l.feature_on).unwrap_or(ctx.feature_on) {
            return Some(self.reject(
                seq,
                &ctx.device_id,
                codes::KEYBOARD_OFF,
                "keyboard is off on the PC",
                none,
            ));
        }
        if !self.hub.is_owner(&ctx.device_id) {
            return Some(match self.hub.owner() {
                Some(_) => self.reject(
                    seq,
                    &ctx.device_id,
                    codes::KEYBOARD_BUSY,
                    "another phone is using the keyboard",
                    none,
                ),
                None => self.reject(
                    seq,
                    &ctx.device_id,
                    codes::KEYBOARD_NOT_CLAIMED,
                    "keyboard is not claimed",
                    none,
                ),
            });
        }
        if self.hub.resync_required(&ctx.device_id) {
            return Some(self.reject(
                seq,
                &ctx.device_id,
                codes::INJECT_FAILED_PARTIAL,
                "resync needed before more keyboard input",
                none,
            ));
        }
        if ctx.per_app_enabled {
            if let Some(app) = self.injector.foreground_app() {
                if ctx.app_rules.get(&app.to_lowercase()) == Some(&false) {
                    return Some(self.reject(
                        seq,
                        &ctx.device_id,
                        codes::KEYBOARD_BLOCKED_APP,
                        "keyboard is not allowed in the focused app",
                        none,
                    ));
                }
            }
        }
        None
    }

    /// Inject one net edit (backspaces + text) as a single unit where the
    /// platform can. Long text still chunks/pastes exactly like
    /// `insert_long_text_partial`; the backspaces ride in the same batch
    /// as the first chunk instead of a separate batch before it.
    /// Err carries exactly what landed, for mirror + phone resync.
    fn inject_edit(
        &mut self,
        backspaces: u32,
        text: &str,
        ctx: &KeyboardContext,
    ) -> std::result::Result<(), (InjectError, AppliedInfo)> {
        if backspaces == 0 {
            return match insert_long_text_partial(&mut self.injector, text, ctx.options) {
                Ok(()) => Ok(()),
                Err((e, applied_text)) => Err((
                    e,
                    AppliedInfo {
                        text: applied_text,
                        ..Default::default()
                    },
                )),
            };
        }
        if text.is_empty() {
            return match self
                .injector
                .key(KeyKind::Backspace, backspaces, ctx.options)
            {
                Ok(()) => Ok(()),
                Err(e) => {
                    let applied_backspaces = match &e {
                        InjectError::Partial { applied_keys, .. } => *applied_keys,
                        _ => 0,
                    };
                    Err((
                        e,
                        AppliedInfo {
                            backspaces: applied_backspaces,
                            ..Default::default()
                        },
                    ))
                }
            };
        }
        if ctx.options.paste_long_text && grapheme_count(text) >= PASTE_THRESHOLD_GRAPHEMES {
            // Clipboard paste cannot share a batch with the backspaces;
            // keep the old two-step path for this opt-in case only.
            self.injector
                .key(KeyKind::Backspace, backspaces, ctx.options)
                .map_err(|e| {
                    let applied_backspaces = match &e {
                        InjectError::Partial { applied_keys, .. } => *applied_keys,
                        _ => 0,
                    };
                    (
                        e,
                        AppliedInfo {
                            backspaces: applied_backspaces,
                            ..Default::default()
                        },
                    )
                })?;
            return match insert_long_text_partial(&mut self.injector, text, ctx.options) {
                Ok(()) => Ok(()),
                Err((e, applied_text)) => Err((
                    e,
                    AppliedInfo {
                        backspaces,
                        text: applied_text,
                        keys: 0,
                    },
                )),
            };
        }
        let mut applied_text = String::new();
        for (index, chunk) in chunk_text(text, MAX_TEXT_GRAPHEMES).iter().enumerate() {
            // The backspaces ride with the first chunk in one batch.
            let result = if index == 0 {
                self.injector.edit(backspaces, chunk, ctx.options)
            } else {
                self.injector.insert_text(chunk, ctx.options)
            };
            match result {
                Ok(()) => applied_text.push_str(chunk),
                Err(e) => {
                    let (mut landed_backspaces, chunk_applied) = match &e {
                        InjectError::Partial {
                            applied_text,
                            applied_keys,
                            ..
                        } => (*applied_keys, applied_text.clone()),
                        // A non-partial failure reports nothing landed
                        // (the Windows batcher only returns it then, and
                        // the default edit() converts later failures to
                        // Partial once the backspaces are in).
                        _ => (0, String::new()),
                    };
                    if index > 0 {
                        // The edit call already succeeded.
                        landed_backspaces = backspaces;
                    }
                    applied_text.push_str(&chunk_applied);
                    return Err((
                        e,
                        AppliedInfo {
                            backspaces: landed_backspaces,
                            text: applied_text,
                            keys: 0,
                        },
                    ));
                }
            }
        }
        Ok(())
    }

    /// Inject a run of same-kind messages (all Edit, or all TextInsert,
    /// same device/session) that queued up together as ONE net edit, so
    /// the receiving app only ever sees the latest state, never the
    /// intermediate delete/retype states between them. Outcomes align
    /// with `items`: success acks every seq; failure reports the net
    /// applied part on the first seq (its base is the pre-run field, so
    /// the phone's resync fold lands on the real PC state) and an empty
    /// partial rejection for the rest, exactly as sequential handling
    /// would reject the stale diffs behind a partial failure.
    pub fn handle_coalesced(
        &mut self,
        items: &[(Envelope, KeyboardContext)],
    ) -> Vec<KeyboardOutcome> {
        debug_assert!(items.len() >= 2);
        let ctx = &items[0].1;
        let mut net_backspaces = 0u32;
        let mut net_text = String::new();
        for (env, _) in items {
            let (backspaces, text) = coalescable_edit(env)
                .expect("queue only coalesces validated edit/insert messages")
                .1;
            let composed = compose_edits((net_backspaces, &net_text), (backspaces, &text));
            net_backspaces = composed.0;
            net_text = composed.1;
        }
        if let Some(rejection) = self.precheck(items[0].0.seq, ctx) {
            let (code, message) = match &rejection {
                KeyboardOutcome::Rejected { code, message, .. } => (*code, message.clone()),
                _ => unreachable!("precheck only rejects"),
            };
            // Sequential handling would reject the first with this code
            // and, when that code breaks the diff chain, the rest as
            // stale partials; otherwise each gets the same rejection.
            let breaks_chain = matches!(
                code,
                codes::INJECT_FAILED
                    | codes::INJECT_FAILED_PARTIAL
                    | codes::ELEVATED_WINDOW
                    | codes::KEYBOARD_BLOCKED_APP
            );
            let mut outcomes = vec![rejection];
            for (env, item_ctx) in &items[1..] {
                outcomes.push(if breaks_chain {
                    self.reject(
                        env.seq,
                        &item_ctx.device_id,
                        codes::INJECT_FAILED_PARTIAL,
                        "resync needed before more keyboard input",
                        AppliedInfo::default(),
                    )
                } else {
                    self.reject(
                        env.seq,
                        &item_ctx.device_id,
                        code,
                        &message,
                        AppliedInfo::default(),
                    )
                });
            }
            return outcomes;
        }
        if net_backspaces == 0 && net_text.is_empty() {
            // Typed and deleted again while queued: nothing reaches the
            // other app at all.
            self.hub.set_error(None);
            return items
                .iter()
                .map(|(env, _)| KeyboardOutcome::Applied { seq: env.seq })
                .collect();
        }
        match self.inject_edit(net_backspaces, &net_text, ctx) {
            Ok(()) => {
                self.hub.mirror_apply(net_backspaces, &net_text);
                self.hub.set_error(None);
                items
                    .iter()
                    .map(|(env, _)| KeyboardOutcome::Applied { seq: env.seq })
                    .collect()
            }
            Err((e, applied)) => {
                if !applied.is_empty() {
                    self.hub.mirror_apply(applied.backspaces, &applied.text);
                }
                let code = if !applied.is_empty() || e.code() == codes::INJECT_FAILED_PARTIAL {
                    codes::INJECT_FAILED_PARTIAL
                } else {
                    e.code()
                };
                let mut outcomes = vec![self.reject(
                    items[0].0.seq,
                    &ctx.device_id,
                    code,
                    &e.to_string(),
                    applied,
                )];
                for (env, item_ctx) in &items[1..] {
                    outcomes.push(self.reject(
                        env.seq,
                        &item_ctx.device_id,
                        codes::INJECT_FAILED_PARTIAL,
                        "resync needed before more keyboard input",
                        AppliedInfo::default(),
                    ));
                }
                outcomes
            }
        }
    }

    /// Handle one envelope. Non-keyboard types return Ignored.
    pub fn handle(&mut self, env: &Envelope, ctx: &KeyboardContext) -> KeyboardOutcome {
        let is_keyboard = matches!(
            env.msg_type,
            MessageType::TextInsert | MessageType::Key | MessageType::Edit
        );
        if !is_keyboard {
            return KeyboardOutcome::Ignored;
        }
        if let Some(rejection) = self.precheck(env.seq, ctx) {
            return rejection;
        }

        // Err carries (error, applied): exactly what part of this message
        // reached the PC before the failure.
        let result: std::result::Result<(), (InjectError, AppliedInfo)> = (|| {
            match env.msg_type {
                MessageType::TextInsert => {
                    let payload: TextInsertPayload = env.payload_as().map_err(|e| {
                        (InjectError::Failed(e.to_string()), AppliedInfo::default())
                    })?;
                    payload.validate().map_err(|e| {
                        (InjectError::Failed(e.to_string()), AppliedInfo::default())
                    })?;
                    match insert_long_text_partial(&mut self.injector, &payload.text, ctx.options) {
                        Ok(()) => {
                            self.hub.mirror_apply(0, &payload.text);
                            Ok(())
                        }
                        Err((e, applied_text)) => {
                            if !applied_text.is_empty() {
                                self.hub.mirror_apply(0, &applied_text);
                            }
                            Err((
                                e,
                                AppliedInfo {
                                    text: applied_text,
                                    ..Default::default()
                                },
                            ))
                        }
                    }
                }
                MessageType::Edit => {
                    let payload: EditPayload = env.payload_as().map_err(|e| {
                        (InjectError::Failed(e.to_string()), AppliedInfo::default())
                    })?;
                    payload.validate().map_err(|e| {
                        (InjectError::Failed(e.to_string()), AppliedInfo::default())
                    })?;
                    // Backspaces + text as one injection unit, never a
                    // delete batch followed by a separate text batch.
                    match self.inject_edit(payload.backspaces, &payload.text, ctx) {
                        Ok(()) => {
                            self.hub.mirror_apply(payload.backspaces, &payload.text);
                            Ok(())
                        }
                        Err((e, applied)) => {
                            if !applied.is_empty() {
                                self.hub.mirror_apply(applied.backspaces, &applied.text);
                            }
                            Err((e, applied))
                        }
                    }
                }
                MessageType::Key => {
                    let payload: KeyPayload = env.payload_as().map_err(|e| {
                        (InjectError::Failed(e.to_string()), AppliedInfo::default())
                    })?;
                    payload.validate().map_err(|e| {
                        (InjectError::Failed(e.to_string()), AppliedInfo::default())
                    })?;
                    if let Err(e) = self.injector.key(payload.key, payload.count, ctx.options) {
                        let applied_keys = match &e {
                            InjectError::Partial { applied_keys, .. } => *applied_keys,
                            _ => 0,
                        };
                        if applied_keys > 0 {
                            self.hub.mirror_key(payload.key, applied_keys);
                        }
                        return Err((
                            e,
                            AppliedInfo {
                                keys: applied_keys,
                                ..Default::default()
                            },
                        ));
                    }
                    self.hub.mirror_key(payload.key, payload.count);
                    Ok(())
                }
                _ => unreachable!(),
            }
        })();

        match result {
            Ok(()) => {
                self.hub.set_error(None);
                KeyboardOutcome::Applied { seq: env.seq }
            }
            Err((e, applied)) => {
                if !applied.is_empty() || e.code() == codes::INJECT_FAILED_PARTIAL {
                    return self.reject(
                        env.seq,
                        &ctx.device_id,
                        codes::INJECT_FAILED_PARTIAL,
                        "part of the text was typed before the failure; resync needed",
                        applied,
                    );
                }
                // A malformed payload is the phone's bug, not an injection
                // failure; keep the codes distinct.
                let code = if e.code() == codes::INJECT_FAILED
                    && matches!(
                        env.msg_type,
                        MessageType::TextInsert | MessageType::Edit | MessageType::Key
                    )
                    && payload_is_malformed(env)
                {
                    codes::BAD_KEYBOARD_MESSAGE
                } else {
                    e.code()
                };
                self.reject(env.seq, &ctx.device_id, code, &e.to_string(), applied)
            }
        }
    }
}

fn payload_is_malformed(env: &Envelope) -> bool {
    match env.msg_type {
        MessageType::TextInsert => env
            .payload_as::<TextInsertPayload>()
            .map(|p| p.validate().is_err())
            .unwrap_or(true),
        MessageType::Edit => env
            .payload_as::<EditPayload>()
            .map(|p| p.validate().is_err())
            .unwrap_or(true),
        MessageType::Key => env
            .payload_as::<KeyPayload>()
            .map(|p| p.validate().is_err())
            .unwrap_or(true),
        _ => false,
    }
}

/// Compose two consecutive edits into the single net edit with the same
/// effect on the field: `next`'s backspaces first eat into `first`'s
/// inserted text, and only the remainder deletes before it. Intermediate
/// states between the two never reach the receiving app.
fn compose_edits(first: (u32, &str), next: (u32, &str)) -> (u32, String) {
    // Backspaces delete edit units, so they eat that many units of the
    // first edit's inserted text (a vowel sign goes alone, not with its
    // base consonant).
    let first_clusters = crate::grapheme::edit_units(first.1);
    let eaten = next.0 as usize;
    if eaten <= first_clusters.len() {
        let kept: String = first_clusters[..first_clusters.len() - eaten].concat();
        (first.0, format!("{kept}{}", next.1))
    } else {
        (
            first.0 + next.0 - first_clusters.len() as u32,
            next.1.to_string(),
        )
    }
}

/// Which coalescing run a message can join. Edit and TextInsert never
/// mix: their failure/resync accounting on the phone differs (an insert
/// fold ignores backspaces), so a kind change is a barrier, as are Key
/// messages (Enter can submit in the receiving app), claim/release
/// barriers, and another device/session.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum CoalesceKind {
    Edit,
    Insert,
}

/// The (kind, backspaces, text) of a message that may coalesce, when its
/// payload parses and validates. Malformed messages return None and are
/// handled individually so they keep their bad-message rejection.
fn coalescable_edit(env: &Envelope) -> Option<(CoalesceKind, (u32, String))> {
    match env.msg_type {
        MessageType::Edit => {
            let payload: EditPayload = env.payload_as().ok()?;
            payload.validate().ok()?;
            Some((CoalesceKind::Edit, (payload.backspaces, payload.text)))
        }
        MessageType::TextInsert => {
            let payload: TextInsertPayload = env.payload_as().ok()?;
            payload.validate().ok()?;
            Some((CoalesceKind::Insert, (0, payload.text)))
        }
        _ => None,
    }
}

/// Ordered injection queue: one worker thread owns the receiver, so keyboard
/// messages from every session inject in arrival order and each ack is sent
/// only after its injection finished. Rapid consecutive edits/inserts from
/// one session that are already queued (or land within a few ms) coalesce
/// into one net injection of the latest state.
pub struct KeyboardQueue {
    sender: mpsc::Sender<QueueItem>,
}

enum QueueItem {
    Message { env: Envelope, ctx: KeyboardContext },
    Claim { ctx: KeyboardContext },
    Release { ctx: KeyboardContext },
}

impl QueueItem {
    fn ctx(&self) -> &KeyboardContext {
        match self {
            QueueItem::Message { ctx, .. }
            | QueueItem::Claim { ctx }
            | QueueItem::Release { ctx } => ctx,
        }
    }
}

impl KeyboardQueue {
    pub fn spawn<I, F>(receiver: KeyboardReceiver<I>, on_outcome: F) -> Self
    where
        I: TextInjector + 'static,
        F: Fn(&KeyboardContext, KeyboardOutcome) + Send + 'static,
    {
        let (sender, rx) = mpsc::channel::<QueueItem>();
        std::thread::spawn(move || {
            let mut receiver = receiver;
            // An item that stopped a coalescing run (barrier, other
            // session, other kind) is processed next, in order.
            let mut pending: Option<QueueItem> = None;
            loop {
                let item = match pending.take() {
                    Some(item) => item,
                    None => match rx.recv() {
                        Ok(item) => item,
                        Err(_) => break,
                    },
                };
                let coalesce_kind = match &item {
                    QueueItem::Message { env, .. } => coalescable_edit(env).map(|(kind, _)| kind),
                    _ => None,
                };
                let Some(kind) = coalesce_kind else {
                    let outcome = match &item {
                        QueueItem::Message { env, ctx } => receiver.handle(env, ctx),
                        QueueItem::Claim { ctx } => receiver.handle_claim(ctx),
                        QueueItem::Release { ctx } => receiver.handle_release(ctx),
                    };
                    on_outcome(item.ctx(), outcome);
                    continue;
                };
                // Collect the run: everything already queued plus what
                // lands within a few ms (pipelined edits over Wi-Fi/USB
                // jitter), bounded so a flood cannot starve barriers.
                // The window only delays the ack by that much; it never
                // waits for the phone, which is ack-paced in Live mode.
                let mut run: Vec<(Envelope, KeyboardContext)> = Vec::new();
                let QueueItem::Message { env, ctx } = item else {
                    unreachable!("coalesce kind implies a message")
                };
                run.push((env, ctx));
                let deadline = std::time::Instant::now() + std::time::Duration::from_millis(4);
                while run.len() < 64 {
                    let wait = deadline.saturating_duration_since(std::time::Instant::now());
                    match rx.recv_timeout(wait) {
                        Ok(QueueItem::Message { env, ctx })
                            if coalescable_edit(&env).map(|(k, _)| k) == Some(kind)
                                && ctx.device_id == run[0].1.device_id
                                && ctx.session_id == run[0].1.session_id
                                && ctx.feature_on == run[0].1.feature_on
                                && ctx.options == run[0].1.options
                                && ctx.per_app_enabled == run[0].1.per_app_enabled
                                && ctx.app_rules == run[0].1.app_rules =>
                        {
                            run.push((env, ctx));
                        }
                        Ok(other) => {
                            pending = Some(other);
                            break;
                        }
                        Err(_) => break,
                    }
                }
                if run.len() == 1 {
                    let (env, ctx) = &run[0];
                    let outcome = receiver.handle(env, ctx);
                    on_outcome(ctx, outcome);
                } else {
                    let outcomes = receiver.handle_coalesced(&run);
                    for ((_, ctx), outcome) in run.iter().zip(outcomes) {
                        on_outcome(ctx, outcome);
                    }
                }
            }
        });
        Self { sender }
    }

    pub fn submit(&self, env: Envelope, ctx: KeyboardContext) -> Result<()> {
        self.sender
            .send(QueueItem::Message { env, ctx })
            .map_err(|_| CoreError::Closed)
    }

    /// Enqueue a claim barrier behind everything already queued.
    pub fn submit_claim(&self, ctx: KeyboardContext) -> Result<()> {
        self.sender
            .send(QueueItem::Claim { ctx })
            .map_err(|_| CoreError::Closed)
    }

    /// Enqueue a release barrier behind everything already queued.
    pub fn submit_release(&self, ctx: KeyboardContext) -> Result<()> {
        self.sender
            .send(QueueItem::Release { ctx })
            .map_err(|_| CoreError::Closed)
    }
}

/// Claim the keyboard slot for a connected phone from the desktop side.
///
/// The keyboard is a background service: it must work whatever page the
/// desktop window shows, and while the window sits in the tray. It therefore
/// cannot depend on the desktop Keyboard page being open, nor solely on the
/// phone's keyboard-screen claim arriving (that claim is rejected while the
/// feature is off, and nothing re-sent it after the desktop enabled the
/// feature, leaving the phone unclaimed with the feature showing on). The
/// desktop claims on session connect and on feature enable; the phone's own
/// claim stays as an idempotent re-claim, and its release on leaving the
/// keyboard screen still frees the slot. Keyboard messages themselves still
/// never auto-claim.
///
/// `only_if_free` is for the connect path: a merely-connected second phone
/// must not be told "keyboard busy" for a claim it never asked for. The
/// explicit desktop enable passes false so the user gets the busy answer.
/// Returns whether a claim barrier was queued.
pub fn submit_background_claim(
    hub: &KeyboardHub,
    queue: &KeyboardQueue,
    ctx: KeyboardContext,
    feature_on: bool,
    only_if_free: bool,
) -> bool {
    if ctx.device_id.is_empty() || !feature_on {
        return false;
    }
    if only_if_free {
        if let Some(owner) = hub.owner() {
            if owner != ctx.device_id {
                return false;
            }
        }
    }
    queue.submit_claim(ctx).is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{EditPayload, KeyPayload, TextInsertPayload};

    fn env(seq: u64, ty: MessageType, payload: serde_json::Value) -> Envelope {
        Envelope::new(ty, seq, payload)
    }

    fn receiver() -> KeyboardReceiver<MockInjector> {
        // Explicit claim, exactly as the phone's feature_state does; keyboard
        // messages themselves never claim.
        let hub = KeyboardHub::new();
        hub.claim("phone-a").unwrap();
        KeyboardReceiver::new(hub, MockInjector::new())
    }

    #[test]
    fn batcher_later_flush_total_failure_reports_earlier_applied_part() {
        // Regression: a batch crossing the 512-event cap flushes mid-way.
        // The first flush lands, the next flush inserts nothing at all;
        // the error must still be Partial carrying the first part, not a
        // plain Failed that would make the caller resend landed text/keys.
        for (applied_text, applied_keys) in [("আমি".to_string(), 0), (String::new(), 3)] {
            let mut batcher = InjectBatcher::<u8>::new();
            let mut calls = 0usize;
            let mut send = |_: &[u8]| {
                calls += 1;
                if calls == 1 {
                    Ok(())
                } else {
                    Err((InjectError::Failed("blocked".into()), 0))
                }
            };
            let group = |text: String, keys: u32| InjectGroup {
                inputs: vec![0u8; 300],
                applied_text: text,
                applied_keys: keys,
            };
            // 300 events queued; the next group crosses the cap, so the
            // first group flushes (and lands) before it is queued.
            batcher
                .push_group(group(applied_text.clone(), applied_keys), &mut send)
                .unwrap();
            batcher.push_group(group("x".into(), 1), &mut send).unwrap();
            // Queueing a third group flushes the second, which fails whole.
            let err = batcher
                .push_group(group("y".into(), 1), &mut send)
                .unwrap_err();
            assert_eq!(
                err,
                InjectError::Partial {
                    message: "text injection failed: blocked".into(),
                    applied_text,
                    applied_keys,
                }
            );
        }

        // Nothing ever landed: the plain failure is reported as-is.
        let mut batcher = InjectBatcher::<u8>::new();
        batcher
            .push_group(
                InjectGroup {
                    inputs: vec![0u8; 2],
                    applied_text: "x".into(),
                    applied_keys: 0,
                },
                &mut |_| Ok(()),
            )
            .unwrap();
        let err = batcher
            .flush(&mut |_| Err((InjectError::Failed("blocked".into()), 0)))
            .unwrap_err();
        assert_eq!(err, InjectError::Failed("blocked".into()));
    }

    #[test]
    fn desktop_clear_all_mirror_shadow_reconciles_held_diff() {
        let mut rx = receiver();
        let ctx = KeyboardContext::new("phone-a");
        rx.handle(
            &env(
                1,
                MessageType::Edit,
                serde_json::json!({"backspaces": 0, "text": "abcd"}),
            ),
            &ctx,
        );
        assert_eq!(rx.hub().mirror(), "abcd");
        // Desktop Clear All: mirror empties at once, phone diff is held.
        rx.hub().set_mirror("", true);
        assert_eq!(rx.hub().mirror(), "");
        // Next phone edit: diff from the old baseline ("abcd" -> "wxyz").
        // Applied to the shadow, not the empty mirror, or it would
        // delete twice and lose the text.
        rx.handle(
            &env(
                2,
                MessageType::Edit,
                serde_json::json!({"backspaces": 4, "text": "wxyz"}),
            ),
            &ctx,
        );
        assert_eq!(rx.injector().field, "wxyz");
        assert_eq!(rx.hub().mirror(), "wxyz");
        // Repeated desktop edits keep the original shadow: delete "yz"
        // in the mirror, then paste "X", then the phone types "f"
        // (diff "wxyz" -> "wxXf" is backspaces 2 + "Xf").
        rx.hub().set_mirror("wx", true);
        rx.hub().set_mirror("wxX", true);
        rx.handle(
            &env(
                3,
                MessageType::Edit,
                serde_json::json!({"backspaces": 2, "text": "Xf"}),
            ),
            &ctx,
        );
        assert_eq!(rx.hub().mirror(), "wxXf");
        // Compose set_mirror owes no shadow: the next insert appends.
        rx.hub().set_mirror("", false);
        rx.handle(
            &env(
                4,
                MessageType::TextInsert,
                serde_json::json!({"text": "নতুন"}),
            ),
            &ctx,
        );
        assert_eq!(rx.hub().mirror(), "নতুন");
    }

    #[test]
    fn text_edit_key_flow_and_mirror() {
        let mut rx = receiver();
        let ctx = KeyboardContext::new("phone-a");
        let out = rx.handle(
            &env(
                1,
                MessageType::TextInsert,
                serde_json::json!({"text": "আমি"}),
            ),
            &ctx,
        );
        assert_eq!(out, KeyboardOutcome::Applied { seq: 1 });
        // আমি -> আমরা: two backspaces (ি, then ম), then মরা.
        let out = rx.handle(
            &env(
                2,
                MessageType::Edit,
                serde_json::json!({"backspaces": 2, "text": "মরা"}),
            ),
            &ctx,
        );
        assert_eq!(out, KeyboardOutcome::Applied { seq: 2 });
        assert_eq!(rx.injector().field, "আমরা");
        assert_eq!(rx.hub().mirror(), "আমরা");
        rx.handle(
            &env(
                3,
                MessageType::Key,
                serde_json::json!({"key": "enter", "count": 1}),
            ),
            &ctx,
        );
        rx.handle(
            &env(
                4,
                MessageType::Key,
                serde_json::json!({"key": "tab", "count": 2}),
            ),
            &ctx,
        );
        assert_eq!(rx.injector().field, "আমরা\n\t\t");
    }

    #[test]
    fn second_phone_rejected_until_first_releases() {
        let mut rx = receiver();
        let a = KeyboardContext::new("phone-a");
        let b = KeyboardContext::new("phone-b");
        let msg = |seq| {
            env(
                seq,
                MessageType::TextInsert,
                serde_json::json!({"text": "x"}),
            )
        };
        assert!(matches!(
            rx.handle(&msg(1), &a),
            KeyboardOutcome::Applied { .. }
        ));
        match rx.handle(&msg(1), &b) {
            KeyboardOutcome::Rejected { code, .. } => assert_eq!(code, codes::KEYBOARD_BUSY),
            other => panic!("expected busy rejection, got {other:?}"),
        }
        assert_eq!(rx.injector().field, "x", "second phone text must not land");
        rx.hub().release("phone-a");
        // Release alone does not let B in: B must claim explicitly.
        match rx.handle(&msg(2), &b) {
            KeyboardOutcome::Rejected { code, .. } => {
                assert_eq!(code, codes::KEYBOARD_NOT_CLAIMED)
            }
            other => panic!("expected not-claimed rejection, got {other:?}"),
        }
        rx.hub().claim("phone-b").unwrap();
        assert!(matches!(
            rx.handle(&msg(3), &b),
            KeyboardOutcome::Applied { .. }
        ));
    }

    #[test]
    fn feature_off_rejects_without_injecting() {
        let mut rx = receiver();
        let mut ctx = KeyboardContext::new("phone-a");
        ctx.feature_on = false;
        match rx.handle(
            &env(1, MessageType::TextInsert, serde_json::json!({"text": "x"})),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, .. } => assert_eq!(code, codes::KEYBOARD_OFF),
            other => panic!("{other:?}"),
        }
        assert_eq!(rx.injector().field, "");
    }

    #[test]
    fn oversize_and_bad_payloads_rejected() {
        let mut rx = receiver();
        let ctx = KeyboardContext::new("phone-a");
        let big = "আ".repeat(MAX_TEXT_GRAPHEMES + 1);
        match rx.handle(
            &env(1, MessageType::TextInsert, serde_json::json!({"text": big})),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, .. } => {
                assert_eq!(code, codes::BAD_KEYBOARD_MESSAGE)
            }
            other => panic!("{other:?}"),
        }
        match rx.handle(
            &env(
                2,
                MessageType::Key,
                serde_json::json!({"key": "enter", "count": 0}),
            ),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, .. } => {
                assert_eq!(code, codes::BAD_KEYBOARD_MESSAGE)
            }
            other => panic!("{other:?}"),
        }
        match rx.handle(
            &env(
                3,
                MessageType::Key,
                serde_json::json!({"key": "space", "count": 1}),
            ),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, .. } => {
                assert_eq!(code, codes::BAD_KEYBOARD_MESSAGE)
            }
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn per_app_rule_blocks_only_explicit_false() {
        let mut rx = receiver();
        rx.injector_mut().foreground = Some("Game.exe".into());
        let mut ctx = KeyboardContext::new("phone-a");
        ctx.per_app_enabled = true;
        ctx.app_rules.insert("game.exe".into(), false);
        match rx.handle(
            &env(1, MessageType::TextInsert, serde_json::json!({"text": "x"})),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, .. } => {
                assert_eq!(code, codes::KEYBOARD_BLOCKED_APP)
            }
            other => panic!("{other:?}"),
        }
        // Rule master switch off -> allowed again, after the phone re-claims
        // (the blocked message broke the diff chain).
        ctx.per_app_enabled = false;
        rx.hub().claim("phone-a").unwrap();
        assert!(matches!(
            rx.handle(
                &env(2, MessageType::TextInsert, serde_json::json!({"text": "x"})),
                &ctx
            ),
            KeyboardOutcome::Applied { .. }
        ));
        // App with no rule (null) is allowed even with the master on.
        rx.injector_mut().foreground = Some("notepad.exe".into());
        ctx.per_app_enabled = true;
        assert!(matches!(
            rx.handle(
                &env(3, MessageType::TextInsert, serde_json::json!({"text": "y"})),
                &ctx
            ),
            KeyboardOutcome::Applied { .. }
        ));
    }

    #[test]
    fn injector_failure_surfaces_code_and_no_ack() {
        let mut rx = receiver();
        rx.injector_mut().fail_next = Some(InjectError::ElevatedWindow);
        let ctx = KeyboardContext::new("phone-a");
        match rx.handle(
            &env(7, MessageType::TextInsert, serde_json::json!({"text": "x"})),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { seq, code, .. } => {
                assert_eq!(seq, 7);
                assert_eq!(code, codes::ELEVATED_WINDOW);
            }
            other => panic!("{other:?}"),
        }
        assert_eq!(rx.hub().last_error_code(), Some(codes::ELEVATED_WINDOW));
    }

    #[test]
    fn long_text_chunked_typing_and_paste_option() {
        let mut mock = MockInjector::new();
        mock.clipboard = Some("previous".into());
        let text = "ক্ষ".repeat(4500);
        // Typing path: chunks of <=2000 graphemes.
        insert_long_text(&mut mock, &text, InjectOptions::default()).unwrap();
        let text_events: Vec<&MockEvent> = mock
            .events
            .iter()
            .filter(|e| matches!(e, MockEvent::Text(_)))
            .collect();
        assert_eq!(text_events.len(), 3);
        assert_eq!(mock.field, text);
        assert_eq!(mock.paste_count, 0);
        // Paste path only when enabled, clipboard restored.
        let mut mock = MockInjector::new();
        mock.clipboard = Some("previous".into());
        let options = InjectOptions {
            paste_long_text: true,
            ..Default::default()
        };
        insert_long_text(&mut mock, &text, options).unwrap();
        assert_eq!(mock.paste_count, 1);
        assert_eq!(mock.clipboard.as_deref(), Some("previous"));
        assert_eq!(mock.field, text);
        // Short text never pastes even when enabled.
        let mut mock = MockInjector::new();
        insert_long_text(&mut mock, "short", options).unwrap();
        assert_eq!(mock.paste_count, 0);
    }

    #[test]
    fn queue_preserves_order_and_acks_after_inject() {
        let hub = KeyboardHub::new();
        hub.claim("phone-a").unwrap();
        let rx = KeyboardReceiver::new(hub.clone(), MockInjector::new());
        let (tx, outcomes) = mpsc::channel();
        let queue = KeyboardQueue::spawn(rx, move |_ctx, outcome| {
            let _ = tx.send(outcome);
        });
        let ctx = KeyboardContext::new("phone-a");
        for (seq, text) in [(1, "আ"), (2, "মি"), (3, " ভালো")] {
            queue
                .submit(
                    env(
                        seq,
                        MessageType::TextInsert,
                        serde_json::json!({"text": text}),
                    ),
                    ctx.clone(),
                )
                .unwrap();
        }
        let got: Vec<KeyboardOutcome> = (0..3).map(|_| outcomes.recv().unwrap()).collect();
        assert_eq!(
            got,
            vec![
                KeyboardOutcome::Applied { seq: 1 },
                KeyboardOutcome::Applied { seq: 2 },
                KeyboardOutcome::Applied { seq: 3 },
            ]
        );
        assert_eq!(hub.mirror(), "আমি ভালো");
    }

    fn background_queue(hub: &KeyboardHub) -> (KeyboardQueue, mpsc::Receiver<KeyboardOutcome>) {
        let rx = KeyboardReceiver::new(hub.clone(), MockInjector::new());
        let (tx, outcomes) = mpsc::channel();
        let queue = KeyboardQueue::spawn(rx, move |_ctx, outcome| {
            let _ = tx.send(outcome);
        });
        (queue, outcomes)
    }

    // Background keyboard: the desktop claims on connect, so phone text
    // lands without the desktop Keyboard page being open and without the
    // phone's keyboard-screen claim ever being sent.
    #[test]
    fn background_claim_lets_text_land_without_phone_claim() {
        let hub = KeyboardHub::new();
        let (queue, outcomes) = background_queue(&hub);
        let mut ctx = KeyboardContext::new("phone-a");
        ctx.session_id = 7;
        assert!(submit_background_claim(
            &hub,
            &queue,
            ctx.clone(),
            true,
            true
        ));
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Claimed);
        assert_eq!(hub.owner().as_deref(), Some("phone-a"));
        queue
            .submit(
                env(
                    1,
                    MessageType::TextInsert,
                    serde_json::json!({"text": "আমি"}),
                ),
                ctx,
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
        let hub = KeyboardHub::new();
        let (queue, outcomes) = background_queue(&hub);
        let ctx = KeyboardContext::new("phone-a");
        // Feature off on the desktop: no claim is queued at connect.
        assert!(!submit_background_claim(
            &hub,
            &queue,
            ctx.clone(),
            false,
            true
        ));
        assert_eq!(hub.owner(), None);
        // Another phone already owns the slot: connect must not queue a
        // claim (no spurious busy), and the explicit desktop enable must
        // not steal it either.
        hub.claim("phone-b").unwrap();
        assert!(!submit_background_claim(
            &hub,
            &queue,
            ctx.clone(),
            true,
            true
        ));
        assert!(submit_background_claim(&hub, &queue, ctx, true, false));
        match outcomes.recv().unwrap() {
            KeyboardOutcome::ClaimRejected { code, .. } => {
                assert_eq!(code, codes::KEYBOARD_BUSY)
            }
            other => panic!("expected busy rejection, got {other:?}"),
        }
        assert_eq!(hub.owner().as_deref(), Some("phone-b"));
    }

    #[test]
    fn payload_shapes_are_canonical() {
        // The exact JSON both sides must produce/accept.
        let insert = serde_json::to_value(TextInsertPayload { text: "আ".into() }).unwrap();
        assert_eq!(insert, serde_json::json!({"text": "আ"}));
        let key = serde_json::to_value(KeyPayload {
            key: KeyKind::Backspace,
            count: 3,
        })
        .unwrap();
        assert_eq!(key, serde_json::json!({"key": "backspace", "count": 3}));
        let edit = serde_json::to_value(EditPayload {
            backspaces: 2,
            text: "ক্ষ".into(),
        })
        .unwrap();
        assert_eq!(edit, serde_json::json!({"backspaces": 2, "text": "ক্ষ"}));
    }

    #[test]
    fn partial_edit_failure_mirrors_applied_part() {
        let mut rx = receiver();
        let ctx = KeyboardContext::new("phone-a");
        rx.handle(
            &env(
                1,
                MessageType::TextInsert,
                serde_json::json!({"text": "আমি ভালো"}),
            ),
            &ctx,
        );
        // The edit is one injection unit now: 1 unit lands (the
        // backspace), the replacement text does not.
        rx.injector_mut().partial_next = Some(1);
        let out = rx.handle(
            &env(
                2,
                MessageType::Edit,
                serde_json::json!({"backspaces": 1, "text": "খারাপ"}),
            ),
            &ctx,
        );
        match out {
            KeyboardOutcome::Rejected { code, applied, .. } => {
                assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                assert_eq!(applied.backspaces, 1);
                assert_eq!(applied.text, "");
            }
            other => panic!("expected partial rejection, got {other:?}"),
        }
        // One backspace removes the ো code point only, leaving ভাল.
        assert_eq!(rx.hub().mirror(), "আমি ভাল");
        assert_eq!(rx.injector().field, "আমি ভাল");
    }

    #[test]
    fn live_check_rechecked_at_injection_time() {
        let mut rx = receiver();
        let mut ctx = KeyboardContext::new("phone-a");
        ctx.live_check = Some(Arc::new(|_| LiveCheck {
            feature_on: false,
            revoked: false,
        }));
        let out = rx.handle(
            &env(1, MessageType::TextInsert, serde_json::json!({"text": "x"})),
            &ctx,
        );
        match out {
            KeyboardOutcome::Rejected { code, .. } => assert_eq!(code, codes::KEYBOARD_OFF),
            other => panic!("expected off rejection, got {other:?}"),
        }
        assert_eq!(rx.injector().field, "");
        ctx.live_check = Some(Arc::new(|_| LiveCheck {
            feature_on: true,
            revoked: true,
        }));
        let out = rx.handle(
            &env(2, MessageType::TextInsert, serde_json::json!({"text": "y"})),
            &ctx,
        );
        assert!(matches!(out, KeyboardOutcome::Rejected { .. }));
        assert_eq!(rx.injector().field, "");
    }

    #[test]
    fn released_claim_queued_message_cannot_auto_claim() {
        // Blocker: a queued/late message after release used to re-claim the
        // keyboard by itself and inject.
        let mut rx = receiver();
        let ctx = KeyboardContext::new("phone-a");
        assert!(matches!(
            rx.handle(
                &env(1, MessageType::TextInsert, serde_json::json!({"text": "x"})),
                &ctx
            ),
            KeyboardOutcome::Applied { .. }
        ));
        rx.hub().release("phone-a");
        match rx.handle(
            &env(
                2,
                MessageType::TextInsert,
                serde_json::json!({"text": "late"}),
            ),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, .. } => {
                assert_eq!(code, codes::KEYBOARD_NOT_CLAIMED)
            }
            other => panic!("expected not-claimed, got {other:?}"),
        }
        assert_eq!(rx.hub().owner(), None, "late message must not auto-claim");
        assert_eq!(rx.injector().field, "x");
    }

    /// Injector that blocks inside its first call until the test opens the
    /// gate, optionally failing that call partly.
    struct BlockingInjector {
        entered: mpsc::Sender<()>,
        gate: mpsc::Receiver<()>,
        calls: usize,
        field: String,
        /// First call lands only this prefix, then fails Partial.
        partial_first: Option<String>,
    }
    impl TextInjector for BlockingInjector {
        fn insert_text(
            &mut self,
            text: &str,
            _o: InjectOptions,
        ) -> std::result::Result<(), InjectError> {
            self.calls += 1;
            if self.calls == 1 {
                let _ = self.entered.send(());
                let _ = self.gate.recv();
                if let Some(applied) = self.partial_first.take() {
                    self.field.push_str(&applied);
                    return Err(InjectError::Partial {
                        message: "mock partial".into(),
                        applied_text: applied,
                        applied_keys: 0,
                    });
                }
            }
            self.field.push_str(text);
            Ok(())
        }
        fn key(
            &mut self,
            _k: KeyKind,
            _c: u32,
            _o: InjectOptions,
        ) -> std::result::Result<(), InjectError> {
            Ok(())
        }
    }

    fn blocking_queue(
        hub: &KeyboardHub,
        partial_first: Option<String>,
    ) -> (
        KeyboardQueue,
        mpsc::Receiver<KeyboardOutcome>,
        mpsc::Receiver<()>,
        mpsc::Sender<()>,
    ) {
        let (entered_tx, entered_rx) = mpsc::channel();
        let (gate_tx, gate_rx) = mpsc::channel();
        let rx = KeyboardReceiver::new(
            hub.clone(),
            BlockingInjector {
                entered: entered_tx,
                gate: gate_rx,
                calls: 0,
                field: String::new(),
                partial_first,
            },
        );
        let (tx, outcomes) = mpsc::channel();
        let queue = KeyboardQueue::spawn(rx, move |_ctx, outcome| {
            let _ = tx.send(outcome);
        });
        (queue, outcomes, entered_rx, gate_tx)
    }

    #[test]
    fn release_barrier_never_overtakes_queued_edit() {
        // Worker blocked on edit 1, edit 2 queued, then release.
        let hub = KeyboardHub::new();
        hub.claim_session("phone-a", 7).unwrap();
        let (queue, outcomes, entered, gate) = blocking_queue(&hub, None);
        let mut ctx = KeyboardContext::new("phone-a");
        ctx.session_id = 7;
        let insert = |seq, text| {
            env(
                seq,
                MessageType::TextInsert,
                serde_json::json!({"text": text}),
            )
        };
        queue.submit(insert(1, "a"), ctx.clone()).unwrap();
        entered.recv().unwrap();
        queue.submit(insert(2, "b"), ctx.clone()).unwrap();
        queue.submit_release(ctx.clone()).unwrap();
        queue.submit(insert(3, "c"), ctx).unwrap();
        gate.send(()).unwrap();
        assert_eq!(
            outcomes.recv().unwrap(),
            KeyboardOutcome::Applied { seq: 1 }
        );
        assert_eq!(
            outcomes.recv().unwrap(),
            KeyboardOutcome::Applied { seq: 2 },
            "queued edit before the release must still land"
        );
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Released);
        match outcomes.recv().unwrap() {
            KeyboardOutcome::Rejected { seq, code, .. } => {
                assert_eq!(seq, 3);
                assert_eq!(code, codes::KEYBOARD_NOT_CLAIMED);
            }
            other => panic!("expected not-claimed rejection, got {other:?}"),
        }
        assert_eq!(hub.owner(), None);
        assert_eq!(hub.mirror(), "ab");
    }

    #[test]
    fn claim_barrier_never_overtakes_stale_diff() {
        // Insert "abc" lands only "a" (partial), a stale diff "d" (computed
        // assuming "abc" landed) is queued behind it, then the phone re-
        // claims to resync and sends the remainder "bcd".
        let hub = KeyboardHub::new();
        hub.claim_session("phone-a", 7).unwrap();
        let (queue, outcomes, entered, gate) = blocking_queue(&hub, Some("a".to_string()));
        let mut ctx = KeyboardContext::new("phone-a");
        ctx.session_id = 7;
        let insert = |seq, text| {
            env(
                seq,
                MessageType::TextInsert,
                serde_json::json!({"text": text}),
            )
        };
        queue.submit(insert(1, "abc"), ctx.clone()).unwrap();
        entered.recv().unwrap();
        queue.submit(insert(2, "d"), ctx.clone()).unwrap();
        queue.submit_claim(ctx.clone()).unwrap();
        queue.submit(insert(3, "bcd"), ctx).unwrap();
        gate.send(()).unwrap();
        match outcomes.recv().unwrap() {
            KeyboardOutcome::Rejected {
                seq, code, applied, ..
            } => {
                assert_eq!(seq, 1);
                assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                assert_eq!(applied.text, "a");
            }
            other => panic!("expected partial rejection, got {other:?}"),
        }
        match outcomes.recv().unwrap() {
            KeyboardOutcome::Rejected {
                seq, code, applied, ..
            } => {
                assert_eq!(seq, 2);
                assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                assert!(applied.is_empty(), "stale diff must not land");
            }
            other => panic!("expected resync rejection, got {other:?}"),
        }
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Claimed);
        assert_eq!(
            outcomes.recv().unwrap(),
            KeyboardOutcome::Applied { seq: 3 }
        );
        assert_eq!(hub.mirror(), "abcd", "no duplicate from the stale diff");
    }

    #[test]
    fn claim_barrier_outcomes_busy_off_and_stale_session_release() {
        // Claim replies come through the outcome callback: busy for a second
        // phone, keyboard_off when the feature is off, and a stale session's
        // release cannot drop a newer claim.
        let hub = KeyboardHub::new();
        let rx = KeyboardReceiver::new(hub.clone(), MockInjector::new());
        let (tx, outcomes) = mpsc::channel();
        let queue = KeyboardQueue::spawn(rx, move |_ctx, outcome| {
            let _ = tx.send(outcome);
        });
        let mut a = KeyboardContext::new("phone-a");
        a.session_id = 7;
        let mut b = KeyboardContext::new("phone-b");
        b.session_id = 8;
        queue.submit_claim(a.clone()).unwrap();
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Claimed);
        queue.submit_claim(b.clone()).unwrap();
        match outcomes.recv().unwrap() {
            KeyboardOutcome::ClaimRejected { code, .. } => {
                assert_eq!(code, codes::KEYBOARD_BUSY)
            }
            other => panic!("expected busy claim rejection, got {other:?}"),
        }
        // Feature off at process time rejects the claim itself.
        let mut off = b.clone();
        off.feature_on = false;
        queue.submit_claim(off).unwrap();
        match outcomes.recv().unwrap() {
            KeyboardOutcome::ClaimRejected { code, .. } => {
                assert_eq!(code, codes::KEYBOARD_OFF)
            }
            other => panic!("expected off claim rejection, got {other:?}"),
        }
        // Same device reconnects (session 9) and re-claims; the old session 7
        // teardown release must not drop that claim.
        let mut a_new = a.clone();
        a_new.session_id = 9;
        queue.submit_claim(a_new.clone()).unwrap();
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Claimed);
        queue.submit_release(a.clone()).unwrap();
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Released);
        assert_eq!(hub.owner().as_deref(), Some("phone-a"));
        queue.submit_release(a_new).unwrap();
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Released);
        assert_eq!(hub.owner(), None);
        queue.submit_claim(b).unwrap();
        assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Claimed);
    }

    #[test]
    fn partial_insert_reports_applied_prefix_and_blocks_stale_diffs() {
        // Failure inside one chunk: exactly the landed prefix is reported,
        // stale queued diffs are rejected until re-claim, and only the
        // remainder needs resending (no duplicate).
        let mut rx = receiver();
        let ctx = KeyboardContext::new("phone-a");
        rx.injector_mut().partial_next = Some(2);
        match rx.handle(
            &env(
                1,
                MessageType::TextInsert,
                serde_json::json!({"text": "আমি ভালো"}),
            ),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, applied, .. } => {
                assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                // Two edit units landed: আ, ম (the ি did not).
                assert_eq!(applied.text, "আম");
            }
            other => panic!("expected partial, got {other:?}"),
        }
        assert_eq!(rx.injector().field, "আম");
        assert_eq!(rx.hub().mirror(), "আম");
        // Stale diff (computed assuming the whole insert landed).
        match rx.handle(
            &env(
                2,
                MessageType::Edit,
                serde_json::json!({"backspaces": 0, "text": " আছি"}),
            ),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, applied, .. } => {
                assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                assert!(applied.is_empty());
            }
            other => panic!("expected resync rejection, got {other:?}"),
        }
        assert_eq!(rx.injector().field, "আম");
        // Explicit re-claim is the resync point; remainder only.
        rx.hub().claim("phone-a").unwrap();
        assert!(matches!(
            rx.handle(
                &env(
                    3,
                    MessageType::TextInsert,
                    serde_json::json!({"text": "ি ভালো"})
                ),
                &ctx
            ),
            KeyboardOutcome::Applied { .. }
        ));
        assert_eq!(rx.injector().field, "আমি ভালো", "no duplicate prefix");
    }

    #[test]
    fn partial_key_and_backspace_report_applied_counts() {
        let mut rx = receiver();
        let ctx = KeyboardContext::new("phone-a");
        rx.handle(
            &env(
                1,
                MessageType::TextInsert,
                serde_json::json!({"text": "abcd"}),
            ),
            &ctx,
        );
        rx.injector_mut().partial_next = Some(2);
        match rx.handle(
            &env(
                2,
                MessageType::Key,
                serde_json::json!({"key": "backspace", "count": 5}),
            ),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, applied, .. } => {
                assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                assert_eq!(applied.keys, 2);
            }
            other => panic!("expected partial key, got {other:?}"),
        }
        assert_eq!(rx.injector().field, "ab");
        rx.hub().claim("phone-a").unwrap();
        // Edit whose backspaces only partly land.
        rx.injector_mut().partial_next = Some(1);
        match rx.handle(
            &env(
                3,
                MessageType::Edit,
                serde_json::json!({"backspaces": 2, "text": "xy"}),
            ),
            &ctx,
        ) {
            KeyboardOutcome::Rejected { code, applied, .. } => {
                assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                assert_eq!(applied.backspaces, 1);
                assert_eq!(applied.text, "");
            }
            other => panic!("expected partial edit, got {other:?}"),
        }
        assert_eq!(rx.injector().field, "a");
        assert_eq!(rx.hub().mirror(), "a");
    }

    #[test]
    fn paste_partial_never_falls_back_to_typing() {
        struct PastePartial;
        impl TextInjector for PastePartial {
            fn insert_text(
                &mut self,
                _t: &str,
                _o: InjectOptions,
            ) -> std::result::Result<(), InjectError> {
                panic!("typing fallback after a landed paste would duplicate")
            }
            fn key(
                &mut self,
                _k: KeyKind,
                _c: u32,
                _o: InjectOptions,
            ) -> std::result::Result<(), InjectError> {
                Ok(())
            }
            fn paste_text(
                &mut self,
                text: &str,
                _o: InjectOptions,
            ) -> std::result::Result<(), InjectError> {
                Err(InjectError::Partial {
                    message: "paste landed, then failed".into(),
                    applied_text: text.to_string(),
                    applied_keys: 0,
                })
            }
        }
        let text = "আ".repeat(2500);
        let options = InjectOptions {
            paste_long_text: true,
            ..Default::default()
        };
        let (err, applied) =
            insert_long_text_partial(&mut PastePartial, &text, options).unwrap_err();
        assert_eq!(err.code(), codes::INJECT_FAILED_PARTIAL);
        assert_eq!(applied, text);
    }

    #[test]
    fn compose_edits_net_state() {
        // Avro-style composition steps collapse to the latest state.
        let net = compose_edits((1, "আম"), (2, "আমি"));
        assert_eq!(net, (1, "আমি".to_string()));
        let net = compose_edits((net.0, &net.1), (0, " ভালো"));
        assert_eq!(net, (1, "আমি ভালো".to_string()));
        // Backspaces eating past the inserted text delete before it.
        assert_eq!(compose_edits((0, "abc"), (5, "x")), (2, "x".to_string()));
        // Typed and deleted again: a noop.
        assert_eq!(compose_edits((0, "abc"), (3, "")), (0, String::new()));
        // Bengali backspaces eat one code point each: one press on ক্ষ
        // removes ষ only (leaving ক্), three remove the whole conjunct.
        assert_eq!(compose_edits((0, "ক্ষ"), (1, "ক")), (0, "ক্ক".to_string()));
        assert_eq!(compose_edits((0, "ক্ষ"), (3, "ক")), (0, "ক".to_string()));
    }

    #[test]
    fn single_edit_is_one_injection_unit() {
        // Backspace + text must not reach the other app as two batches
        // with a delete-only state in between.
        let mut rx = receiver();
        let ctx = KeyboardContext::new("phone-a");
        rx.handle(
            &env(1, MessageType::TextInsert, serde_json::json!({"text": "আ"})),
            &ctx,
        );
        rx.handle(
            &env(
                2,
                MessageType::Edit,
                serde_json::json!({"backspaces": 1, "text": "আমি"}),
            ),
            &ctx,
        );
        assert_eq!(
            rx.injector().events,
            vec![
                MockEvent::Text("আ".into()),
                MockEvent::Edit(1, "আমি".into()),
            ]
        );
        assert_eq!(rx.injector().field, "আমি");
    }

    /// Records injection units + field, optionally blocking inside the
    /// first insert so a run of edits queues up behind it, and optionally
    /// failing the first edit partly.
    struct RecordingInjector {
        events: Arc<Mutex<Vec<MockEvent>>>,
        field: Arc<Mutex<String>>,
        gate: Option<(mpsc::Sender<()>, mpsc::Receiver<()>)>,
        fail_edit_partial: Option<(u32, String)>,
    }
    impl TextInjector for RecordingInjector {
        fn insert_text(
            &mut self,
            text: &str,
            _o: InjectOptions,
        ) -> std::result::Result<(), InjectError> {
            if let Some((entered, gate)) = self.gate.take() {
                let _ = entered.send(());
                let _ = gate.recv();
            }
            self.events
                .lock()
                .unwrap()
                .push(MockEvent::Text(text.to_string()));
            self.field.lock().unwrap().push_str(text);
            Ok(())
        }
        fn key(
            &mut self,
            key: KeyKind,
            count: u32,
            _o: InjectOptions,
        ) -> std::result::Result<(), InjectError> {
            self.events.lock().unwrap().push(MockEvent::Key(key, count));
            let mut field = self.field.lock().unwrap();
            for _ in 0..count {
                match key {
                    KeyKind::Backspace => apply_edit(&mut field, 1, ""),
                    KeyKind::Enter => field.push('\n'),
                    KeyKind::Tab => field.push('\t'),
                }
            }
            Ok(())
        }
        fn edit(
            &mut self,
            backspaces: u32,
            text: &str,
            _o: InjectOptions,
        ) -> std::result::Result<(), InjectError> {
            if let Some((applied_backspaces, applied_text)) = self.fail_edit_partial.take() {
                self.events
                    .lock()
                    .unwrap()
                    .push(MockEvent::Edit(applied_backspaces, applied_text.clone()));
                apply_edit(
                    &mut self.field.lock().unwrap(),
                    applied_backspaces,
                    &applied_text,
                );
                return Err(InjectError::Partial {
                    message: "mock partial coalesced edit".into(),
                    applied_text,
                    applied_keys: applied_backspaces,
                });
            }
            self.events
                .lock()
                .unwrap()
                .push(MockEvent::Edit(backspaces, text.to_string()));
            apply_edit(&mut self.field.lock().unwrap(), backspaces, text);
            Ok(())
        }
    }

    fn recording_queue(
        hub: &KeyboardHub,
        fail_edit_partial: Option<(u32, String)>,
    ) -> (
        KeyboardQueue,
        mpsc::Receiver<KeyboardOutcome>,
        Arc<Mutex<Vec<MockEvent>>>,
        Arc<Mutex<String>>,
        mpsc::Receiver<()>,
        mpsc::Sender<()>,
    ) {
        let events = Arc::new(Mutex::new(Vec::new()));
        let field = Arc::new(Mutex::new(String::new()));
        let (entered_tx, entered_rx) = mpsc::channel();
        let (gate_tx, gate_rx) = mpsc::channel();
        let rx = KeyboardReceiver::new(
            hub.clone(),
            RecordingInjector {
                events: events.clone(),
                field: field.clone(),
                gate: Some((entered_tx, gate_rx)),
                fail_edit_partial,
            },
        );
        let (tx, outcomes) = mpsc::channel();
        let queue = KeyboardQueue::spawn(rx, move |_ctx, outcome| {
            let _ = tx.send(outcome);
        });
        (queue, outcomes, events, field, entered_rx, gate_tx)
    }

    #[test]
    fn queue_coalesces_rapid_edits_into_latest_state() {
        // A rapid edit series queued behind a slow injection injects
        // once, as the net latest state; intermediate states never
        // reach the other app, and every seq still acks in order.
        let hub = KeyboardHub::new();
        hub.claim("phone-a").unwrap();
        let (queue, outcomes, events, field, entered, gate) = recording_queue(&hub, None);
        let ctx = KeyboardContext::new("phone-a");
        queue
            .submit(
                env(1, MessageType::TextInsert, serde_json::json!({"text": "আ"})),
                ctx.clone(),
            )
            .unwrap();
        entered.recv().unwrap();
        for (seq, backspaces, text) in [(2, 1, "আম"), (3, 2, "আমি"), (4, 0, " ভালো")]
        {
            queue
                .submit(
                    env(
                        seq,
                        MessageType::Edit,
                        serde_json::json!({"backspaces": backspaces, "text": text}),
                    ),
                    ctx.clone(),
                )
                .unwrap();
        }
        gate.send(()).unwrap();
        for seq in 1..=4 {
            assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Applied { seq });
        }
        assert_eq!(
            *events.lock().unwrap(),
            vec![
                MockEvent::Text("আ".into()),
                MockEvent::Edit(1, "আমি ভালো".into()),
            ],
            "three queued edits, one net injection, no intermediate state"
        );
        assert_eq!(*field.lock().unwrap(), "আমি ভালো");
        assert_eq!(hub.mirror(), "আমি ভালো");
    }

    #[test]
    fn queue_coalesced_noop_injects_nothing() {
        // Typed and deleted again while queued: the other app sees
        // nothing at all.
        let hub = KeyboardHub::new();
        hub.claim("phone-a").unwrap();
        let (queue, outcomes, events, field, entered, gate) = recording_queue(&hub, None);
        let ctx = KeyboardContext::new("phone-a");
        queue
            .submit(
                env(1, MessageType::TextInsert, serde_json::json!({"text": "x"})),
                ctx.clone(),
            )
            .unwrap();
        entered.recv().unwrap();
        queue
            .submit(
                env(
                    2,
                    MessageType::Edit,
                    serde_json::json!({"backspaces": 0, "text": "abc"}),
                ),
                ctx.clone(),
            )
            .unwrap();
        queue
            .submit(
                env(
                    3,
                    MessageType::Edit,
                    serde_json::json!({"backspaces": 3, "text": ""}),
                ),
                ctx,
            )
            .unwrap();
        gate.send(()).unwrap();
        for seq in 1..=3 {
            assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Applied { seq });
        }
        assert_eq!(
            *events.lock().unwrap(),
            vec![MockEvent::Text("x".into())],
            "net noop must not inject"
        );
        assert_eq!(*field.lock().unwrap(), "x");
        assert_eq!(hub.mirror(), "x");
    }

    #[test]
    fn queue_coalesced_failure_reports_net_applied_on_first_seq() {
        let hub = KeyboardHub::new();
        hub.claim("phone-a").unwrap();
        let (queue, outcomes, _events, field, entered, gate) =
            recording_queue(&hub, Some((1, "আম".to_string())));
        let ctx = KeyboardContext::new("phone-a");
        queue
            .submit(
                env(1, MessageType::TextInsert, serde_json::json!({"text": "আ"})),
                ctx.clone(),
            )
            .unwrap();
        entered.recv().unwrap();
        for (seq, backspaces, text) in [(2, 1, "আম"), (3, 2, "আমি"), (4, 0, " ভালো")]
        {
            queue
                .submit(
                    env(
                        seq,
                        MessageType::Edit,
                        serde_json::json!({"backspaces": backspaces, "text": text}),
                    ),
                    ctx.clone(),
                )
                .unwrap();
        }
        gate.send(()).unwrap();
        assert_eq!(
            outcomes.recv().unwrap(),
            KeyboardOutcome::Applied { seq: 1 }
        );
        // Net applied part rides on the first seq of the run: its base
        // is the pre-run field, so the phone fold lands exactly on the
        // real PC state. The rest are stale-partial rejections.
        match outcomes.recv().unwrap() {
            KeyboardOutcome::Rejected {
                seq, code, applied, ..
            } => {
                assert_eq!(seq, 2);
                assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                assert_eq!(applied.backspaces, 1);
                assert_eq!(applied.text, "আম");
            }
            other => panic!("expected partial rejection, got {other:?}"),
        }
        for seq in [3, 4] {
            match outcomes.recv().unwrap() {
                KeyboardOutcome::Rejected {
                    seq: got,
                    code,
                    applied,
                    ..
                } => {
                    assert_eq!(got, seq);
                    assert_eq!(code, codes::INJECT_FAILED_PARTIAL);
                    assert!(applied.is_empty());
                }
                other => panic!("expected stale partial rejection, got {other:?}"),
            }
        }
        assert_eq!(*field.lock().unwrap(), "আম");
        assert_eq!(hub.mirror(), "আম");
        assert!(hub.resync_required("phone-a"));
    }

    #[test]
    fn queue_key_barrier_stops_coalescing() {
        // Enter between edits is a barrier (it can submit in the
        // receiving app): edits on either side inject separately, in
        // order, never merged across it.
        let hub = KeyboardHub::new();
        hub.claim("phone-a").unwrap();
        let (queue, outcomes, events, field, entered, gate) = recording_queue(&hub, None);
        let ctx = KeyboardContext::new("phone-a");
        queue
            .submit(
                env(1, MessageType::TextInsert, serde_json::json!({"text": "a"})),
                ctx.clone(),
            )
            .unwrap();
        entered.recv().unwrap();
        queue
            .submit(
                env(
                    2,
                    MessageType::Edit,
                    serde_json::json!({"backspaces": 0, "text": "b"}),
                ),
                ctx.clone(),
            )
            .unwrap();
        queue
            .submit(
                env(
                    3,
                    MessageType::Key,
                    serde_json::json!({"key": "enter", "count": 1}),
                ),
                ctx.clone(),
            )
            .unwrap();
        queue
            .submit(
                env(
                    4,
                    MessageType::Edit,
                    serde_json::json!({"backspaces": 0, "text": "c"}),
                ),
                ctx,
            )
            .unwrap();
        gate.send(()).unwrap();
        for seq in 1..=4 {
            assert_eq!(outcomes.recv().unwrap(), KeyboardOutcome::Applied { seq });
        }
        assert_eq!(
            *events.lock().unwrap(),
            vec![
                MockEvent::Text("a".into()),
                MockEvent::Text("b".into()),
                MockEvent::Key(KeyKind::Enter, 1),
                MockEvent::Text("c".into()),
            ]
        );
        assert_eq!(*field.lock().unwrap(), "ab\nc");
    }

    #[test]
    fn claim_release_lets_second_phone_in() {
        let hub = KeyboardHub::new();
        hub.claim("phone-a").unwrap();
        assert!(hub.claim("phone-b").is_err());
        hub.release("phone-a");
        hub.claim("phone-b").unwrap();
        assert_eq!(hub.owner().as_deref(), Some("phone-b"));
        // Release by a non-owner does nothing.
        hub.release("phone-a");
        assert_eq!(hub.owner().as_deref(), Some("phone-b"));
    }
}
