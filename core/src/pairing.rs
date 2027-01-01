//! Pairing offer: one-time token + 6-digit code, 5 min expiry, 5 wrong tries
//! -> 5 min lock.

use crate::error::{CoreError, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;

pub const PAIRING_TTL_MS: i64 = 5 * 60 * 1000;
pub const PAIRING_LOCK_MS: i64 = 5 * 60 * 1000;
pub const MAX_WRONG_TRIES: u32 = 5;

pub fn fingerprint_hex(public_key: &[u8]) -> String {
    let digest = Sha256::digest(public_key);
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

/// Short human-checkable form, e.g. "a1b2-c3d4-e5f6-0718".
pub fn fingerprint_short(public_key: &[u8]) -> String {
    fingerprint_short_from_hex(&fingerprint_hex(public_key))
}

pub fn fingerprint_short_from_hex(hex: &str) -> String {
    hex[..16.min(hex.len())]
        .as_bytes()
        .chunks(4)
        .map(|c| std::str::from_utf8(c).unwrap_or(""))
        .collect::<Vec<_>>()
        .join("-")
}

fn ct_eq_str(a: &str, b: &str) -> bool {
    // Length is not secret here (fixed-size token/code); content compare is
    // constant-time.
    a.len() == b.len() && a.as_bytes().ct_eq(b.as_bytes()).into()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct QrPayload {
    pub v: u32,
    pub host: String,
    pub port: u16,
    pub token: String,
    pub code: String,
    pub pc_name: String,
    pub pc_pubkey_b64: String,
    pub fingerprint: String,
}

impl QrPayload {
    pub fn to_json(&self) -> String {
        serde_json::to_string(self).expect("QrPayload serializes")
    }
    pub fn from_json(s: &str) -> Result<Self> {
        let qr: QrPayload = serde_json::from_str(s)
            .map_err(|e| CoreError::Invalid(format!("bad QR payload: {e}")))?;
        if qr.v != 1 {
            return Err(CoreError::Invalid(format!(
                "unsupported QR version {}",
                qr.v
            )));
        }
        let pubkey = qr.pc_pubkey()?;
        if fingerprint_hex(&pubkey) != qr.fingerprint {
            return Err(CoreError::Invalid(
                "QR fingerprint does not match PC public key".into(),
            ));
        }
        Ok(qr)
    }
    pub fn pc_pubkey(&self) -> Result<Vec<u8>> {
        B64.decode(&self.pc_pubkey_b64)
            .map_err(|e| CoreError::Invalid(format!("bad pc_pubkey_b64: {e}")))
    }
}

#[derive(Debug, Clone)]
struct Offer {
    /// Monotonic id, unique per offer.
    id: u64,
    token: String,
    code: String,
    expires_at_ms: i64,
    consumed: bool,
}

/// Handle for the offer a credential was checked against.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CheckedOffer {
    pub id: u64,
}

#[derive(Debug, Default)]
pub struct PairingManager {
    offer: Option<Offer>,
    next_offer_id: u64,
    wrong_tries: u32,
    locked_until_ms: i64,
}

impl PairingManager {
    pub fn new() -> Self {
        Self::default()
    }

    /// Create a fresh offer (replaces any previous one).
    pub fn start_offer(&mut self, now_ms: i64) -> (String, String) {
        let mut token_bytes = [0u8; 32];
        rand::thread_rng().fill_bytes(&mut token_bytes);
        let token: String = token_bytes.iter().map(|b| format!("{b:02x}")).collect();
        let code = format!("{:06}", rand::thread_rng().next_u32() % 1_000_000);
        self.next_offer_id += 1;
        self.offer = Some(Offer {
            id: self.next_offer_id,
            token: token.clone(),
            code: code.clone(),
            expires_at_ms: now_ms + PAIRING_TTL_MS,
            consumed: false,
        });
        self.wrong_tries = 0;
        (token, code)
    }

    pub fn current_code(&self, now_ms: i64) -> Option<String> {
        self.offer.as_ref().and_then(|o| {
            if !o.consumed && now_ms < o.expires_at_ms {
                Some(o.code.clone())
            } else {
                None
            }
        })
    }

    pub fn is_locked(&self, now_ms: i64) -> bool {
        now_ms < self.locked_until_ms
    }

    /// When the lock lifts, for the pairing screen's locked state.
    pub fn locked_until_ms(&self, now_ms: i64) -> Option<i64> {
        if self.is_locked(now_ms) {
            Some(self.locked_until_ms)
        } else {
            None
        }
    }

    /// Expiry of the live offer, for the pairing-screen countdown.
    pub fn offer_expires_at_ms(&self, now_ms: i64) -> Option<i64> {
        self.offer.as_ref().and_then(|o| {
            if !o.consumed && now_ms < o.expires_at_ms {
                Some(o.expires_at_ms)
            } else {
                None
            }
        })
    }

    /// Verify a presented token and/or code and consume the offer.
    pub fn verify(&mut self, token: Option<&str>, code: Option<&str>, now_ms: i64) -> Result<()> {
        let checked = self.check(token, code, now_ms)?;
        if self.consume(checked, now_ms) {
            Ok(())
        } else {
            Err(CoreError::PairingExpired)
        }
    }

    /// Check a credential WITHOUT consuming it. Wrong guesses count toward
    /// the lock.
    pub fn check(
        &mut self,
        token: Option<&str>,
        code: Option<&str>,
        now_ms: i64,
    ) -> Result<CheckedOffer> {
        if self.is_locked(now_ms) {
            return Err(CoreError::PairingLocked);
        }
        let offer = match self.offer.as_mut() {
            Some(o) if !o.consumed && now_ms < o.expires_at_ms => o,
            _ => return Err(CoreError::PairingExpired),
        };
        let token_ok = token.map(|t| ct_eq_str(t, &offer.token)).unwrap_or(false);
        let code_ok = code.map(|c| ct_eq_str(c, &offer.code)).unwrap_or(false);
        if token_ok || code_ok {
            return Ok(CheckedOffer { id: offer.id });
        }
        self.wrong_tries += 1;
        if self.wrong_tries >= MAX_WRONG_TRIES {
            self.locked_until_ms = now_ms + PAIRING_LOCK_MS;
            self.wrong_tries = 0;
            if let Some(o) = self.offer.as_mut() {
                o.consumed = true; // burned; a fresh offer is needed after the lock
            }
            return Err(CoreError::PairingLocked);
        }
        Err(CoreError::PairingRejected("wrong token or code".into()))
    }

    /// Consume the exact offer that was checked (one-time).
    pub fn consume(&mut self, checked: CheckedOffer, now_ms: i64) -> bool {
        match self.offer.as_mut() {
            Some(o) if o.id == checked.id && !o.consumed && now_ms < o.expires_at_ms => {
                o.consumed = true;
                self.wrong_tries = 0;
                true
            }
            _ => false,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn qr(token: &str, code: &str, pubkey: &[u8]) -> QrPayload {
        QrPayload {
            v: 1,
            host: "192.168.1.10".into(),
            port: 47110,
            token: token.into(),
            code: code.into(),
            pc_name: "DESKTOP-PC".into(),
            pc_pubkey_b64: B64.encode(pubkey),
            fingerprint: fingerprint_hex(pubkey),
        }
    }

    #[test]
    fn qr_payload_round_trip_and_tamper_check() {
        let pubkey = [7u8; 32];
        let payload = qr("tok", "123456", &pubkey);
        let parsed = QrPayload::from_json(&payload.to_json()).unwrap();
        assert_eq!(parsed.code, "123456");
        assert_eq!(parsed.pc_pubkey().unwrap(), pubkey);

        let mut tampered = payload.clone();
        tampered.pc_pubkey_b64 = B64.encode([9u8; 32]);
        assert!(QrPayload::from_json(&tampered.to_json()).is_err());
    }

    #[test]
    fn token_is_one_time_and_expires() {
        let mut pm = PairingManager::new();
        let (token, _code) = pm.start_offer(1_000);
        assert!(pm.verify(Some(&token), None, 2_000).is_ok());
        // Second use of the same token must fail.
        assert!(matches!(
            pm.verify(Some(&token), None, 3_000),
            Err(CoreError::PairingExpired)
        ));

        let (token2, code2) = pm.start_offer(1_000);
        let after_expiry = 1_000 + PAIRING_TTL_MS + 1;
        assert!(matches!(
            pm.verify(Some(&token2), None, after_expiry),
            Err(CoreError::PairingExpired)
        ));
        assert!(matches!(
            pm.verify(None, Some(&code2), after_expiry),
            Err(CoreError::PairingExpired)
        ));
    }

    #[test]
    fn five_wrong_codes_lock_for_five_minutes() {
        let mut pm = PairingManager::new();
        let (_token, code) = pm.start_offer(0);
        let wrong = if code == "000000" { "111111" } else { "000000" };
        for i in 0..4 {
            assert!(
                matches!(
                    pm.verify(None, Some(wrong), i),
                    Err(CoreError::PairingRejected(_))
                ),
                "try {i}"
            );
        }
        assert!(matches!(
            pm.verify(None, Some(wrong), 10),
            Err(CoreError::PairingLocked)
        ));
        // Even the correct code is refused during the lock.
        assert!(matches!(
            pm.verify(None, Some(&code), 20),
            Err(CoreError::PairingLocked)
        ));
        // The screen can show when the lock lifts; after it, None.
        assert_eq!(pm.locked_until_ms(20), Some(10 + PAIRING_LOCK_MS));
        assert_eq!(pm.locked_until_ms(10 + PAIRING_LOCK_MS), None);
        // After the lock a fresh offer works again.
        let t = 10 + PAIRING_LOCK_MS + 1;
        let (_tok2, code2) = pm.start_offer(t);
        assert!(pm.verify(None, Some(&code2), t + 1).is_ok());
    }

    #[test]
    fn consume_after_refresh_fails_and_fresh_offer_survives() {
        let mut pm = PairingManager::new();
        let (old_token, _old_code) = pm.start_offer(0);
        // Credential checked, then the pairing screen refreshes the offer
        // (expiry) while the desktop confirmation is still pending.
        let checked = pm.check(Some(&old_token), None, 1_000).unwrap();
        let (new_token, _new_code) = pm.start_offer(2_000);
        // The old credential must not pair, and must not burn the new QR.
        assert!(!pm.consume(checked, 3_000));
        assert!(pm.verify(Some(&new_token), None, 4_000).is_ok());

        // Same for the code path, and a second consume of the same checked
        // offer (two racing connections) loses.
        let (_t, code) = pm.start_offer(10_000);
        let checked = pm.check(None, Some(&code), 11_000).unwrap();
        let (_t2, code2) = pm.start_offer(12_000);
        assert!(!pm.consume(checked, 13_000));
        let checked2 = pm.check(None, Some(&code2), 14_000).unwrap();
        assert!(pm.consume(checked2, 15_000));
        assert!(!pm.consume(checked2, 16_000), "one-time");
    }

    #[test]
    fn code_is_six_digits() {
        let mut pm = PairingManager::new();
        for _ in 0..50 {
            let (_t, code) = pm.start_offer(0);
            assert_eq!(code.len(), 6);
            assert!(code.chars().all(|c| c.is_ascii_digit()));
        }
    }
}
