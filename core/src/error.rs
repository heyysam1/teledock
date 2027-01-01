use std::io;

#[derive(Debug, thiserror::Error)]
pub enum CoreError {
    #[error("io error: {0}")]
    Io(#[from] io::Error),
    #[error("json error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("noise error: {0}")]
    Noise(String),
    #[error("protocol version mismatch: got {got}, expected {expected}")]
    VersionMismatch { got: u32, expected: u32 },
    #[error("message too large: {size} bytes (max {max})")]
    Oversize { size: usize, max: usize },
    #[error("unknown or malformed message: {0}")]
    Malformed(String),
    #[error("rate limit exceeded")]
    RateLimited,
    #[error("pairing rejected: {0}")]
    PairingRejected(String),
    #[error("pairing locked, try again later")]
    PairingLocked,
    #[error("pairing offer expired or already used")]
    PairingExpired,
    #[error("device not paired or revoked")]
    NotPaired,
    #[error("connection closed")]
    Closed,
    #[error("invalid data: {0}")]
    Invalid(String),
}

pub type Result<T> = std::result::Result<T, CoreError>;

impl From<snow::Error> for CoreError {
    fn from(e: snow::Error) -> Self {
        CoreError::Noise(e.to_string())
    }
}
