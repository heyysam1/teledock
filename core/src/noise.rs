//! Noise session layer (snow crate). - QR path / reconnect:
//! Noise_IK_25519_ChaChaPoly_SHA256 — phone (initiator) already knows the PC
//! static key from the QR payload. - Code-only path.

use crate::error::{CoreError, Result};
use crate::protocol::{read_frame, write_frame};
use crate::storage::Identity;
use crate::transport::TransportStream;
use std::time::Duration;

pub const IK_PARAMS: &str = "Noise_IK_25519_ChaChaPoly_SHA256";
pub const XX_PARAMS: &str = "Noise_XX_25519_ChaChaPoly_SHA256";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Pattern {
    Ik,
    Xx,
}

impl Pattern {
    fn params(&self) -> &'static str {
        match self {
            Pattern::Ik => IK_PARAMS,
            Pattern::Xx => XX_PARAMS,
        }
    }
    pub fn wire_byte(&self) -> u8 {
        match self {
            Pattern::Ik => 0,
            Pattern::Xx => 1,
        }
    }
    fn from_wire_byte(b: u8) -> Result<Self> {
        match b {
            0 => Ok(Pattern::Ik),
            1 => Ok(Pattern::Xx),
            _ => Err(CoreError::Malformed(format!(
                "unknown handshake pattern byte {b}"
            ))),
        }
    }
}

/// Encrypted transport after a finished handshake.
pub struct Transport {
    state: snow::TransportState,
}

impl Transport {
    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        let mut buf = vec![0u8; plaintext.len() + 16];
        let n = self.state.write_message(plaintext, &mut buf)?;
        buf.truncate(n);
        Ok(buf)
    }
    pub fn decrypt(&mut self, ciphertext: &[u8]) -> Result<Vec<u8>> {
        let mut buf = vec![0u8; ciphertext.len()];
        let n = self.state.read_message(ciphertext, &mut buf)?;
        buf.truncate(n);
        Ok(buf)
    }
}

fn builder(pattern: Pattern, identity: &Identity) -> Result<snow::Builder<'_>> {
    let params: snow::params::NoiseParams = pattern
        .params()
        .parse()
        .map_err(|e: snow::Error| CoreError::Noise(e.to_string()))?;
    Ok(snow::Builder::new(params).local_private_key(&identity.private_key)?)
}

/// Phone side. For IK, `remote_public` is the PC static key (from QR or a
/// previous pairing) and `first_payload` is sent encrypted in message 1.
pub fn initiator_handshake(
    stream: &mut dyn TransportStream,
    pattern: Pattern,
    identity: &Identity,
    remote_public: Option<&[u8]>,
    first_payload: &[u8],
) -> Result<(Transport, Vec<u8>)> {
    initiator_handshake_inner(
        stream,
        pattern,
        identity,
        remote_public,
        first_payload,
        None,
    )
}

/// XX initiator with a human-confirmation hook: after message 2 the PC static
/// key is known, `confirm` is called with it (the phone shows both short
/// fingerprints), and message 3.
pub fn initiator_handshake_xx_confirm(
    stream: &mut dyn TransportStream,
    identity: &Identity,
    confirm: &dyn Fn(&[u8]) -> bool,
) -> Result<(Transport, Vec<u8>)> {
    initiator_handshake_inner(stream, Pattern::Xx, identity, None, b"", Some(confirm))
}

fn initiator_handshake_inner(
    stream: &mut dyn TransportStream,
    pattern: Pattern,
    identity: &Identity,
    remote_public: Option<&[u8]>,
    first_payload: &[u8],
    xx_confirm: Option<&dyn Fn(&[u8]) -> bool>,
) -> Result<(Transport, Vec<u8>)> {
    let mut b = builder(pattern, identity)?;
    if let Some(remote) = remote_public {
        b = b.remote_public_key(remote)?;
    }
    let mut hs = b.build_initiator()?;
    let mut buf = vec![0u8; 65535];
    let mut payload_buf = vec![0u8; 65535];

    // Message 1 (prefixed with the pattern byte so the responder can pick
    // IK/XX).
    let n = hs.write_message(first_payload, &mut buf)?;
    let mut frame = vec![pattern.wire_byte()];
    frame.extend_from_slice(&buf[..n]);
    write_frame(stream, &frame)?;

    // Message 2.
    let msg2 = read_frame(stream)?.ok_or(CoreError::Closed)?;
    hs.read_message(&msg2, &mut payload_buf)?;

    // XX has a message 3; IK is finished after message 2.
    if !hs.is_handshake_finished() {
        if let Some(confirm) = xx_confirm {
            let pc_static = hs
                .get_remote_static()
                .ok_or_else(|| CoreError::Noise("no PC static key after XX msg2".into()))?
                .to_vec();
            if !confirm(&pc_static) {
                return Err(CoreError::PairingRejected("cancelled".into()));
            }
        }
        let n = hs.write_message(&[], &mut buf)?;
        write_frame(stream, &buf[..n])?;
    }
    let remote_static = hs
        .get_remote_static()
        .ok_or_else(|| CoreError::Noise("no remote static key after handshake".into()))?
        .to_vec();
    Ok((
        Transport {
            state: hs.into_transport_mode()?,
        },
        remote_static,
    ))
}

pub struct ResponderHandshake {
    pub transport: Transport,
    pub pattern: Pattern,
    pub remote_static: Vec<u8>,
    /// Decrypted payload of handshake message 1 (IK: pairing credential JSON;
    /// XX: empty by construction).
    pub first_payload: Vec<u8>,
}

/// Desktop side. Completes the handshake but does NOT authenticate the peer;
/// the caller must verify the credential / known key before accepting data,
/// and close the connection on failure.
pub fn responder_handshake(
    stream: &mut dyn TransportStream,
    identity: &Identity,
) -> Result<ResponderHandshake> {
    responder_handshake_timed(stream, identity, None, None)
}

/// Responder with explicit read timeouts.
pub fn responder_handshake_timed(
    stream: &mut dyn TransportStream,
    identity: &Identity,
    handshake_timeout: Option<Duration>,
    xx_confirm_timeout: Option<Duration>,
) -> Result<ResponderHandshake> {
    let first = read_frame(stream)?.ok_or(CoreError::Closed)?;
    if first.is_empty() {
        return Err(CoreError::Malformed("empty handshake frame".into()));
    }
    let pattern = Pattern::from_wire_byte(first[0])?;
    let mut hs = builder(pattern, identity)?.build_responder()?;
    let mut buf = vec![0u8; 65535];
    let mut payload_buf = vec![0u8; 65535];

    let n = hs.read_message(&first[1..], &mut payload_buf)?;
    let first_payload = payload_buf[..n].to_vec();

    let n = hs.write_message(&[], &mut buf)?;
    write_frame(stream, &buf[..n])?;

    if !hs.is_handshake_finished() {
        // XX message 3 only arrives after the user confirms the fingerprints
        // on the phone: human time, not network time.
        if let Some(timeout) = xx_confirm_timeout {
            let _ = stream.set_read_timeout(Some(timeout));
        }
        let msg3 = read_frame(stream);
        if let Some(timeout) = handshake_timeout {
            let _ = stream.set_read_timeout(Some(timeout));
        }
        let msg3 = msg3?.ok_or(CoreError::Closed)?;
        hs.read_message(&msg3, &mut payload_buf)?;
    }
    let remote_static = hs
        .get_remote_static()
        .ok_or_else(|| CoreError::Noise("no remote static key after handshake".into()))?
        .to_vec();
    Ok(ResponderHandshake {
        transport: Transport {
            state: hs.into_transport_mode()?,
        },
        pattern,
        remote_static,
        first_payload,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{TcpListener, TcpStream};

    fn pair_over_loopback(
        pattern: Pattern,
        payload: &[u8],
    ) -> (Transport, Transport, Vec<u8>, Vec<u8>) {
        let pc = Identity::generate().unwrap();
        let phone = Identity::generate().unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let payload = payload.to_vec();
        let phone_pub = phone.public_key.clone();
        let pc_pub = pc.public_key.clone();
        let initiator = std::thread::spawn(move || {
            let mut stream = TcpStream::connect(addr).unwrap();
            let remote = match pattern {
                Pattern::Ik => Some(pc_pub.as_slice()),
                Pattern::Xx => None,
            };
            initiator_handshake(&mut stream, pattern, &phone, remote, &payload).unwrap()
        });
        let (mut stream, _) = listener.accept().unwrap();
        let responder = responder_handshake(&mut stream, &pc).unwrap();
        let (init_transport, init_remote) = initiator.join().unwrap();
        assert_eq!(responder.remote_static, phone_pub);
        assert_eq!(init_remote, pc.public_key);
        (
            init_transport,
            responder.transport,
            responder.first_payload,
            pc.public_key,
        )
    }

    #[test]
    fn ik_handshake_carries_credential_and_encrypts() {
        let (mut phone, mut pc, first_payload, _) =
            pair_over_loopback(Pattern::Ik, br#"{"code":"123456"}"#);
        assert_eq!(first_payload, br#"{"code":"123456"}"#);

        let secret = b"TOP-SECRET-PLAINTEXT-MARKER";
        let ciphertext = phone.encrypt(secret).unwrap();
        assert!(
            !ciphertext.windows(secret.len()).any(|w| w == secret),
            "ciphertext must not contain plaintext"
        );
        assert_eq!(pc.decrypt(&ciphertext).unwrap(), secret);

        let reply = pc.encrypt(b"pong").unwrap();
        assert_eq!(phone.decrypt(&reply).unwrap(), b"pong");
    }

    #[test]
    fn xx_handshake_encrypts_and_learns_pc_key() {
        let (mut phone, mut pc, first_payload, pc_pub) = pair_over_loopback(Pattern::Xx, b"");
        assert!(first_payload.is_empty());
        assert_eq!(pc_pub.len(), 32);
        let ciphertext = phone.encrypt(b"pair_request with code").unwrap();
        assert_eq!(pc.decrypt(&ciphertext).unwrap(), b"pair_request with code");
    }

    #[test]
    fn tampered_ciphertext_is_rejected() {
        let (mut phone, mut pc, _, _) = pair_over_loopback(Pattern::Ik, b"{}");
        let mut ciphertext = phone.encrypt(b"hello").unwrap();
        let last = ciphertext.len() - 1;
        ciphertext[last] ^= 0xff;
        assert!(pc.decrypt(&ciphertext).is_err());
    }
}
