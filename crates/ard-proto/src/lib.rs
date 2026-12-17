pub mod message;
pub mod profile;

pub use message::*;
pub use profile::*;

pub const PROTOCOL_VERSION: u32 = 1;
pub const DEFAULT_PORT: u16 = 48100;
pub const DISCOVERY_PORT: u16 = 48101;
pub const WIRE_MAGIC: [u8; 2] = *b"AR";
pub const MAX_PAYLOAD_LEN: usize = 32 * 1024 * 1024; // 32 MiB safety cap
