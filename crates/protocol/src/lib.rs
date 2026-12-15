//! Wire types for the mesh transport.
//!
//! The frame is deliberately small: a 40-byte relay-visible header followed by an
//! opaque payload. Signature material lives *inside* the payload (see the
//! `mesh-crypto` sealed envelope), never in the header, because relays mutate
//! `ttl`/`hop_count` and therefore cannot verify an end-to-end signature.

pub mod bloom;
pub mod bundle;
pub mod fragment;
pub mod ids;
pub mod packet;
pub mod sync;

/// Frame magic byte.
pub const MAGIC: u8 = 0xB7;
/// Wire format version.
pub const VERSION: u8 = 1;
/// Size of the fixed outer header.
pub const HEADER_LEN: usize = 40;
/// Default hop budget. Matches the spec's 7-hop design point.
pub const MAX_HOP: u8 = 7;
