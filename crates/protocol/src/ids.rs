//! Compact identifiers used across the wire format and the database.

use std::fmt;

use rand::RngCore;

/// 16-byte UUIDv7 packet identifier.
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
pub struct PacketId(pub [u8; 16]);

impl PacketId {
    /// Build a UUIDv7-shaped identifier: 48-bit millisecond timestamp, version
    /// nibble `7`, RFC 4122 variant, remaining bits random.
    pub fn new_v7(now_ms: u64) -> Self {
        let mut bytes = [0u8; 16];
        let ts = now_ms.to_be_bytes();
        bytes[..6].copy_from_slice(&ts[2..]);
        rand::thread_rng().fill_bytes(&mut bytes[6..]);
        bytes[6] = (bytes[6] & 0x0f) | 0x70;
        bytes[8] = (bytes[8] & 0x3f) | 0x80;
        Self(bytes)
    }

    /// Deterministic ID for packets the protocol generates itself, such as
    /// delivery receipts. Domain-separated so the same inputs always produce
    /// the same ID, which makes dedup and simulation reproducible.
    pub fn derive(domain: &[u8], parts: &[&[u8]]) -> Self {
        let mut hasher = blake3::Hasher::new();
        hasher.update(domain);
        for part in parts {
            hasher.update(&(part.len() as u32).to_be_bytes());
            hasher.update(part);
        }
        let digest = hasher.finalize();
        let mut bytes = [0u8; 16];
        bytes.copy_from_slice(&digest.as_bytes()[..16]);
        bytes[6] = (bytes[6] & 0x0f) | 0x70;
        bytes[8] = (bytes[8] & 0x3f) | 0x80;
        Self(bytes)
    }

    pub fn as_bytes(&self) -> &[u8; 16] {
        &self.0
    }

    pub fn from_slice(slice: &[u8]) -> Option<Self> {
        if slice.len() != 16 {
            return None;
        }
        let mut bytes = [0u8; 16];
        bytes.copy_from_slice(slice);
        Some(Self(bytes))
    }

    /// Milliseconds encoded in the UUIDv7 prefix.
    pub fn timestamp_ms(&self) -> u64 {
        let mut ts = [0u8; 8];
        ts[2..].copy_from_slice(&self.0[..6]);
        u64::from_be_bytes(ts)
    }
}

impl fmt::Debug for PacketId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "PacketId({})", hex(&self.0))
    }
}

impl fmt::Display for PacketId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&hex(&self.0))
    }
}

/// 32-byte Ed25519 public key. This is the canonical peer identity; never key
/// anything by Bluetooth MAC address.
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct PeerId(pub [u8; 32]);

impl PeerId {
    pub fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }

    pub fn from_slice(slice: &[u8]) -> Option<Self> {
        if slice.len() != 32 {
            return None;
        }
        let mut bytes = [0u8; 32];
        bytes.copy_from_slice(slice);
        Some(Self(bytes))
    }

    /// First 8 bytes of `BLAKE3(peer_id)`.
    pub fn dest_hint(&self) -> DestHint {
        DestHint::of(self)
    }
}

impl fmt::Debug for PeerId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "PeerId({})", hex(&self.0))
    }
}

impl fmt::Display for PeerId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&hex(&self.0))
    }
}

/// 8-byte routing hint. The all-zero value means "broadcast".
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
pub struct DestHint(pub [u8; 8]);

impl DestHint {
    pub fn of(peer: &PeerId) -> Self {
        let digest = blake3::hash(&peer.0);
        let mut hint = [0u8; 8];
        hint.copy_from_slice(&digest.as_bytes()[..8]);
        Self(hint)
    }

    pub fn from_slice(slice: &[u8]) -> Option<Self> {
        if slice.len() != 8 {
            return None;
        }
        let mut bytes = [0u8; 8];
        bytes.copy_from_slice(slice);
        Some(Self(bytes))
    }

    pub fn broadcast() -> Self {
        Self([0u8; 8])
    }

    pub fn is_broadcast(&self) -> bool {
        self.0 == [0u8; 8]
    }
}

impl fmt::Debug for DestHint {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "DestHint({})", hex(&self.0))
    }
}

impl fmt::Display for DestHint {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&hex(&self.0))
    }
}

pub(crate) fn hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push(DIGITS[(byte >> 4) as usize] as char);
        out.push(DIGITS[(byte & 0x0f) as usize] as char);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uuidv7_has_version_and_variant() {
        let id = PacketId::new_v7(1_700_000_000_123);
        assert_eq!(id.0[6] >> 4, 7);
        assert_eq!(id.0[8] >> 6, 0b10);
        assert_eq!(id.timestamp_ms(), 1_700_000_000_123);
    }

    #[test]
    fn derived_ids_are_stable_and_domain_separated() {
        let a = PacketId::derive(b"receipt", &[b"packet", b"peer"]);
        let b = PacketId::derive(b"receipt", &[b"packet", b"peer"]);
        let c = PacketId::derive(b"other", &[b"packet", b"peer"]);
        assert_eq!(a, b);
        assert_ne!(a, c);
        assert_eq!(a.0[6] >> 4, 7);
        assert_eq!(a.0[8] >> 6, 0b10);
    }

    #[test]
    fn dest_hint_is_deterministic_and_short() {
        let peer = PeerId([9u8; 32]);
        let a = DestHint::of(&peer);
        let b = DestHint::of(&peer);
        assert_eq!(a, b);
        assert_eq!(a.0.len(), 8);
        assert!(!a.is_broadcast());
    }
}
