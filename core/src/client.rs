//! Phone-side client. The Android app implements the same protocol in Kotlin;
//! this Rust client is the mock phone for tests and tooling.

use crate::error::{CoreError, Result};
use crate::noise::{initiator_handshake, initiator_handshake_xx_confirm, Pattern};
use crate::pairing::QrPayload;
use crate::protocol::{MessageType, PairRequestPayload, PairResultPayload};
use crate::session::Session;
use crate::storage::{new_id, Identity};
use std::net::{SocketAddr, TcpStream};
use std::time::Duration;

pub struct PhoneClient {
    pub identity: Identity,
    pub phone_name: String,
    pub phone_id: String,
    /// User-selected path claim sent in pair_request ("usb" when the user
    /// picked the USB tethering path); None = no claim.
    pub transport_claim: Option<String>,
}

impl PhoneClient {
    pub fn new(phone_name: &str) -> Result<Self> {
        Ok(Self {
            identity: Identity::generate()?,
            phone_name: phone_name.to_string(),
            phone_id: new_id(),
            transport_claim: None,
        })
    }

    pub fn with_identity(identity: Identity, phone_name: &str, phone_id: &str) -> Self {
        Self {
            identity,
            phone_name: phone_name.to_string(),
            phone_id: phone_id.to_string(),
            transport_claim: None,
        }
    }

    fn connect(addr: SocketAddr) -> Result<TcpStream> {
        let stream = TcpStream::connect_timeout(&addr, Duration::from_secs(5))?;
        let _ = stream.set_nodelay(true);
        Ok(stream)
    }

    /// Send pair_request as the first transport message (proof of key
    /// possession; the desktop verifies/consumes the credential only now) and
    /// wait for pair_result.
    fn finish(&self, mut session: Session, request: &PairRequestPayload) -> Result<Session> {
        session.set_read_timeout(Some(Duration::from_secs(70)))?;
        session.send_payload(MessageType::PairRequest, request)?;
        let env = session.recv()?;
        if env.msg_type != MessageType::PairResult {
            return Err(CoreError::Malformed(format!(
                "expected pair_result, got {:?}",
                env.msg_type
            )));
        }
        let result: PairResultPayload = env.payload_as()?;
        if !result.ok {
            return Err(CoreError::PairingRejected(
                result.error.unwrap_or_else(|| "pairing rejected".into()),
            ));
        }
        session.set_read_timeout(None)?;
        session.peer_name = result.pc_name;
        session.peer_id = Some(self.phone_id.clone());
        Ok(session)
    }

    /// QR path: Noise IK; token rides in the first transport message.
    pub fn pair_with_qr(&self, qr: &QrPayload) -> Result<Session> {
        let addr: SocketAddr = format!("{}:{}", qr.host, qr.port)
            .parse()
            .map_err(|e| CoreError::Invalid(format!("bad QR host/port: {e}")))?;
        let mut stream = Self::connect(addr)?;
        let request = PairRequestPayload {
            token: Some(qr.token.clone()),
            code: None,
            phone_name: self.phone_name.clone(),
            phone_id: self.phone_id.clone(),
            transport: self.transport_claim.clone(),
        };
        let (transport, remote_static) = initiator_handshake(
            &mut stream,
            Pattern::Ik,
            &self.identity,
            Some(&qr.pc_pubkey()?),
            b"",
        )?;
        self.finish(
            Session::new(Box::new(stream), transport, remote_static)?,
            &request,
        )
    }

    /// Code-only path: Noise XX, code in the first transport message.
    pub fn pair_with_code(&self, addr: SocketAddr, code: &str) -> Result<Session> {
        let mut stream = Self::connect(addr)?;
        let (transport, remote_static) =
            initiator_handshake(&mut stream, Pattern::Xx, &self.identity, None, b"")?;
        let session = Session::new(Box::new(stream), transport, remote_static)?;
        self.finish(
            session,
            &PairRequestPayload {
                token: None,
                code: Some(code.to_string()),
                phone_name: self.phone_name.clone(),
                phone_id: self.phone_id.clone(),
                transport: self.transport_claim.clone(),
            },
        )
    }

    /// Code-only path with the phone-side fingerprint confirmation, like
    /// Android: `confirm` receives the learned PC static key after XX message
    /// 2 and message 3 is only sent if it returns true.
    pub fn pair_with_code_confirm(
        &self,
        addr: SocketAddr,
        code: &str,
        confirm: &dyn Fn(&[u8]) -> bool,
    ) -> Result<Session> {
        let mut stream = Self::connect(addr)?;
        let (transport, remote_static) =
            initiator_handshake_xx_confirm(&mut stream, &self.identity, confirm)?;
        let session = Session::new(Box::new(stream), transport, remote_static)?;
        self.finish(
            session,
            &PairRequestPayload {
                token: None,
                code: Some(code.to_string()),
                phone_name: self.phone_name.clone(),
                phone_id: self.phone_id.clone(),
                transport: self.transport_claim.clone(),
            },
        )
    }

    /// Pair with a code over an already-connected stream (Bluetooth RFCOMM on
    /// Android; in-memory in tests).
    pub fn pair_with_code_over(
        &self,
        mut stream: Box<dyn crate::transport::TransportStream>,
        code: &str,
    ) -> Result<Session> {
        let (transport, remote_static) =
            initiator_handshake(&mut *stream, Pattern::Xx, &self.identity, None, b"")?;
        let session = Session::new(stream, transport, remote_static)?;
        self.finish(
            session,
            &PairRequestPayload {
                token: None,
                code: Some(code.to_string()),
                phone_name: self.phone_name.clone(),
                phone_id: self.phone_id.clone(),
                transport: self.transport_claim.clone(),
            },
        )
    }

    /// Reconnect over an already-connected stream (Bluetooth RFCOMM): Noise
    /// IK, no credential, known key only — same as TCP reconnect.
    pub fn reconnect_over(
        &self,
        mut stream: Box<dyn crate::transport::TransportStream>,
        pc_public_key: &[u8],
    ) -> Result<Session> {
        let request = PairRequestPayload {
            token: None,
            code: None,
            phone_name: self.phone_name.clone(),
            phone_id: self.phone_id.clone(),
            transport: self.transport_claim.clone(),
        };
        let (transport, remote_static) = initiator_handshake(
            &mut *stream,
            Pattern::Ik,
            &self.identity,
            Some(pc_public_key),
            b"",
        )?;
        self.finish(Session::new(stream, transport, remote_static)?, &request)
    }

    /// Reconnect a previously paired phone: Noise IK, no credential; desktop
    /// accepts only the known non-revoked static key.
    pub fn reconnect(&self, addr: SocketAddr, pc_public_key: &[u8]) -> Result<Session> {
        let mut stream = Self::connect(addr)?;
        let request = PairRequestPayload {
            token: None,
            code: None,
            phone_name: self.phone_name.clone(),
            phone_id: self.phone_id.clone(),
            transport: self.transport_claim.clone(),
        };
        let (transport, remote_static) = initiator_handshake(
            &mut stream,
            Pattern::Ik,
            &self.identity,
            Some(pc_public_key),
            b"",
        )?;
        self.finish(
            Session::new(Box::new(stream), transport, remote_static)?,
            &request,
        )
    }
}
