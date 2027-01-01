//! An authenticated, encrypted session over any transport stream (TCP for Wi-
//! Fi/USB tethering, RFCOMM for Bluetooth).

use crate::error::{CoreError, Result};
use crate::noise::Transport;
use crate::protocol::{
    now_ms, read_frame, write_frame, Envelope, ErrorPayload, GuardVerdict, MessageType,
    SessionGuard,
};
use crate::settings::ConnectionKind;
use crate::transport::TransportStream;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

static NEXT_CONN_ID: AtomicU64 = AtomicU64::new(1);

/// Sending half. Clone with [`SessionWriter::try_clone`] for other threads
/// (keyboard queue acks, ping loop).
pub struct SessionWriter {
    /// One lock across seq assignment + encrypt + frame write, shared by
    /// every clone, so concurrent writers (ping loop, keyboard ack,
    /// feature_state push) can never interleave frames or reuse a seq.
    inner: Arc<Mutex<WriterInner>>,
}

struct WriterInner {
    stream: Box<dyn TransportStream>,
    transport: Arc<Mutex<Transport>>,
    send_seq: u64,
}

impl SessionWriter {
    pub fn try_clone(&self) -> Result<Self> {
        Ok(Self {
            inner: self.inner.clone(),
        })
    }

    pub fn send(&mut self, msg_type: MessageType, payload: serde_json::Value) -> Result<u64> {
        let mut inner = self.inner.lock().unwrap();
        inner.send_seq += 1;
        let seq = inner.send_seq;
        let env = Envelope::new(msg_type, seq, payload);
        let plaintext = env.encode()?;
        let ciphertext = inner.transport.lock().unwrap().encrypt(&plaintext)?;
        write_frame(&mut inner.stream, &ciphertext)?;
        Ok(seq)
    }

    pub fn send_payload<T: serde::Serialize>(
        &mut self,
        msg_type: MessageType,
        payload: &T,
    ) -> Result<u64> {
        self.send(msg_type, serde_json::to_value(payload)?)
    }

    /// Send a pre-built envelope as-is (mock client / tests).
    pub fn send_envelope(&mut self, env: &Envelope) -> Result<()> {
        let mut inner = self.inner.lock().unwrap();
        if env.seq > inner.send_seq {
            inner.send_seq = env.seq;
        }
        let plaintext = env.encode()?;
        let ciphertext = inner.transport.lock().unwrap().encrypt(&plaintext)?;
        write_frame(&mut inner.stream, &ciphertext)
    }

    pub fn close(&self) {
        self.inner.lock().unwrap().stream.shutdown();
    }
}

/// Receiving half. Dropping it shuts the stream down (peer sees EOF) and runs
/// the server's active-map cleanup exactly once.
pub struct SessionReader {
    stream: Box<dyn TransportStream>,
    transport: Arc<Mutex<Transport>>,
    guard: SessionGuard,
    pub conn_id: u64,
    on_close: Option<Arc<dyn Fn(u64) + Send + Sync>>,
}

impl SessionReader {
    pub fn set_read_timeout(&self, timeout: Option<Duration>) -> Result<()> {
        self.stream.set_read_timeout(timeout)
    }

    pub fn close(&self) {
        self.stream.shutdown();
    }

    fn send_error_best_effort(&mut self, writer: &mut SessionWriter, code: &str, message: &str) {
        let _ = writer.send_payload(
            MessageType::Error,
            &ErrorPayload {
                code: code.into(),
                message: message.into(),
                seq: None,
                ..Default::default()
            },
        );
    }

    /// Next accepted envelope. Duplicates are silently dropped; rate-limit /
    /// version / oversize / malformed input sends an `error` envelope where
    /// possible (through `writer`) and returns Err — caller closes.
    pub fn recv(&mut self, writer: &mut SessionWriter) -> Result<Envelope> {
        loop {
            let frame = match read_frame(&mut self.stream) {
                Ok(Some(f)) => f,
                Ok(None) => return Err(CoreError::Closed),
                Err(e @ CoreError::Oversize { .. }) => {
                    self.send_error_best_effort(writer, "oversize", &e.to_string());
                    return Err(e);
                }
                Err(e) => return Err(e),
            };
            let plaintext = self.transport.lock().unwrap().decrypt(&frame)?;
            let env = match Envelope::decode(&plaintext) {
                Ok(env) => env,
                Err(e) => {
                    self.send_error_best_effort(writer, "protocol", &e.to_string());
                    return Err(e);
                }
            };
            match self.guard.check(env.seq, now_ms().max(0) as u64) {
                GuardVerdict::Accept => return Ok(env),
                GuardVerdict::Duplicate => continue,
                GuardVerdict::RateLimited => {
                    self.send_error_best_effort(writer, "rate_limited", "too many messages");
                    return Err(CoreError::RateLimited);
                }
            }
        }
    }
}

impl Drop for SessionReader {
    fn drop(&mut self) {
        self.stream.shutdown();
        if let Some(callback) = self.on_close.take() {
            callback(self.conn_id);
        }
    }
}

pub struct Session {
    reader: SessionReader,
    writer: SessionWriter,
    /// Unique per connection; the server keys its active map by this.
    pub conn_id: u64,
    pub peer_name: String,
    /// PairedDevice id on the desktop side; phone_id on the client side.
    pub peer_id: Option<String>,
    pub remote_static: Vec<u8>,
    /// Resolved connection label for the pill (wifi / bluetooth / usb).
    pub transport_kind: ConnectionKind,
}

impl Session {
    pub fn new(
        stream: Box<dyn TransportStream>,
        transport: Transport,
        remote_static: Vec<u8>,
    ) -> Result<Self> {
        let conn_id = NEXT_CONN_ID.fetch_add(1, Ordering::Relaxed);
        let transport = Arc::new(Mutex::new(transport));
        let writer = SessionWriter {
            inner: Arc::new(Mutex::new(WriterInner {
                stream: stream.try_clone_box()?,
                transport: transport.clone(),
                send_seq: 0,
            })),
        };
        Ok(Self {
            reader: SessionReader {
                stream,
                transport,
                guard: SessionGuard::new(),
                conn_id,
                on_close: None,
            },
            writer,
            conn_id,
            peer_name: String::new(),
            peer_id: None,
            remote_static,
            transport_kind: ConnectionKind::Wifi,
        })
    }

    /// Split into reader + writer for the desktop session loop.
    pub fn split(self) -> (SessionReader, SessionWriter) {
        (self.reader, self.writer)
    }

    /// A writer clone for another thread, keeping this session whole.
    pub fn writer(&self) -> Result<SessionWriter> {
        self.writer.try_clone()
    }

    pub fn set_read_timeout(&self, timeout: Option<Duration>) -> Result<()> {
        self.reader.set_read_timeout(timeout)
    }

    /// Clone of the underlying stream (server force-drop on revoke).
    pub fn stream_clone(&self) -> Result<Box<dyn TransportStream>> {
        self.writer.inner.lock().unwrap().stream.try_clone_box()
    }

    pub fn close(&self) {
        self.writer.close();
    }

    /// Cleanup run once when this session is dropped.
    pub fn set_on_close(&mut self, callback: Arc<dyn Fn(u64) + Send + Sync>) {
        self.reader.on_close = Some(callback);
    }

    pub fn send(&mut self, msg_type: MessageType, payload: serde_json::Value) -> Result<u64> {
        self.writer.send(msg_type, payload)
    }

    pub fn send_payload<T: serde::Serialize>(
        &mut self,
        msg_type: MessageType,
        payload: &T,
    ) -> Result<u64> {
        self.writer.send_payload(msg_type, payload)
    }

    pub fn send_envelope(&mut self, env: &Envelope) -> Result<()> {
        self.writer.send_envelope(env)
    }

    pub fn recv(&mut self) -> Result<Envelope> {
        let Self { reader, writer, .. } = self;
        reader.recv(writer)
    }
}
