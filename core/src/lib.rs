//! Tele Dock core: wire protocol, pairing, Noise sessions, settings,
//! storage, keyboard receiver, and transport.

pub mod adb;
pub mod client;
pub mod error;
pub mod grapheme;
pub mod keyboard;
pub mod noise;
pub mod pairing;
pub mod protocol;
pub mod server;
pub mod session;
pub mod settings;
pub mod storage;
pub mod transport;
#[cfg(windows)]
pub mod windows_bluetooth;
#[cfg(windows)]
pub mod windows_inject;

pub use client::PhoneClient;
pub use error::{CoreError, Result};
pub use keyboard::{
    submit_background_claim, AppliedInfo, InjectOptions, KeyboardContext, KeyboardHub,
    KeyboardOutcome, KeyboardQueue, KeyboardReceiver, MockInjector, TextInjector,
};
pub use pairing::QrPayload;
pub use protocol::{Envelope, MessageType};
pub use server::{
    DesktopServer, PairingConfirm, DEFAULT_HANDSHAKE_TIMEOUT, DEFAULT_PORT,
    DEFAULT_XX_CONFIRM_TIMEOUT,
};
pub use session::{Session, SessionReader, SessionWriter};
pub use settings::Settings;
pub use storage::{Identity, PairedDevice, Store};
pub use transport::{BluetoothAvailability, BluetoothDeviceInfo, StreamKind, TransportStream};
