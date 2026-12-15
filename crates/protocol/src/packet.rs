//! Outer frame codec.
//!
//! ```text
//!  0        1        2        3
//!  +--------+--------+--------+--------+
//!  | magic  | version|  type  | flags  |
//!  +--------+--------+--------+--------+
//!  |  ttl   |  hop   |   payload_len   |
//!  +--------+--------+--------+--------+
//!  |        packet_id (16 bytes)       |
//!  +-----------------------------------+
//!  |      dest_hint (8 bytes)          |
//!  +-----------------------------------+
//!  |      created_at (8 bytes, u64)    |
//!  +-----------------------------------+
//!  |      payload (payload_len bytes)  |
//!  +-----------------------------------+
//! ```
//!
//! The spec's optional 64-byte Ed25519 trailer is intentionally *not* part of
//! this struct. A signature over mutable routing fields (`ttl`, `hop_count`)
//! breaks on the first relay, and a per-frame signature costs 64 of the ~142
//! usable bytes at a typical 185-byte BLE MTU. Signatures belong to the sealed
//! inner message, where only the recipient needs to verify them.

use thiserror::Error;

use crate::ids::{DestHint, PacketId};
use crate::{HEADER_LEN, MAGIC, VERSION};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum PacketType {
    Presence = 0x01,
    BloomSync = 0x02,
    Direct = 0x03,
    Group = 0x04,
    Receipt = 0x05,
    WifiHandshake = 0x06,
    /// Enrollment traffic: grants and acknowledgements.
    Provisioning = 0x07,
    /// A signed, cleartext custody receipt broadcast by a relay.
    Custody = 0x08,
}

impl PacketType {
    pub fn from_u8(value: u8) -> Option<Self> {
        match value {
            0x01 => Some(Self::Presence),
            0x02 => Some(Self::BloomSync),
            0x03 => Some(Self::Direct),
            0x04 => Some(Self::Group),
            0x05 => Some(Self::Receipt),
            0x06 => Some(Self::WifiHandshake),
            0x07 => Some(Self::Provisioning),
            0x08 => Some(Self::Custody),
            _ => None,
        }
    }

    pub fn as_u8(self) -> u8 {
        self as u8
    }
}

/// Bit flags carried in the outer header.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Flags(pub u8);

impl Flags {
    pub const IS_FRAGMENT: u8 = 1 << 0;
    pub const IS_COMPRESSED: u8 = 1 << 1;
    pub const REQUIRES_ACK: u8 = 1 << 2;
    pub const HIGH_PRIORITY_SOS: u8 = 1 << 3;
    /// The sender asks the next relay to take formal custody.
    pub const CUSTODY_REQUESTED: u8 = 1 << 4;

    pub fn contains(self, flag: u8) -> bool {
        self.0 & flag != 0
    }

    pub fn insert(&mut self, flag: u8) {
        self.0 |= flag;
    }

    pub fn with(mut self, flag: u8) -> Self {
        self.insert(flag);
        self
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Header {
    pub packet_type: PacketType,
    pub flags: Flags,
    pub ttl: u8,
    pub hop_count: u8,
    pub payload_len: u16,
    pub packet_id: PacketId,
    pub dest_hint: DestHint,
    pub created_at: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Frame {
    pub header: Header,
    pub payload: Vec<u8>,
}

impl Frame {
    pub fn new(
        packet_type: PacketType,
        flags: Flags,
        ttl: u8,
        dest_hint: DestHint,
        packet_id: PacketId,
        created_at: u64,
        payload: Vec<u8>,
    ) -> Result<Self, ProtocolError> {
        if payload.len() > u16::MAX as usize {
            return Err(ProtocolError::PayloadTooLarge(payload.len()));
        }
        Ok(Self {
            header: Header {
                packet_type,
                flags,
                ttl,
                hop_count: 0,
                payload_len: payload.len() as u16,
                packet_id,
                dest_hint,
                created_at,
            },
            payload,
        })
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(HEADER_LEN + self.payload.len());
        self.encode_into(&mut out);
        out
    }

    pub fn encode_into(&self, out: &mut Vec<u8>) {
        out.push(MAGIC);
        out.push(VERSION);
        out.push(self.header.packet_type.as_u8());
        out.push(self.header.flags.0);
        out.push(self.header.ttl);
        out.push(self.header.hop_count);
        out.extend_from_slice(&self.header.payload_len.to_be_bytes());
        out.extend_from_slice(self.header.packet_id.as_bytes());
        out.extend_from_slice(&self.header.dest_hint.0);
        out.extend_from_slice(&self.header.created_at.to_be_bytes());
        out.extend_from_slice(&self.payload);
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtocolError> {
        if bytes.len() < HEADER_LEN {
            return Err(ProtocolError::Truncated(bytes.len()));
        }
        if bytes[0] != MAGIC {
            return Err(ProtocolError::BadMagic(bytes[0]));
        }
        if bytes[1] != VERSION {
            return Err(ProtocolError::UnsupportedVersion(bytes[1]));
        }
        let packet_type =
            PacketType::from_u8(bytes[2]).ok_or(ProtocolError::UnknownPacketType(bytes[2]))?;
        let flags = Flags(bytes[3]);
        let ttl = bytes[4];
        let hop_count = bytes[5];
        let payload_len = u16::from_be_bytes([bytes[6], bytes[7]]);
        let packet_id = PacketId::from_slice(&bytes[8..24]).expect("fixed slice length");
        let dest_hint = DestHint::from_slice(&bytes[24..32]).expect("fixed slice length");
        let created_at = u64::from_be_bytes(bytes[32..40].try_into().expect("fixed slice length"));

        let actual = bytes.len() - HEADER_LEN;
        if actual != payload_len as usize {
            return Err(ProtocolError::LengthMismatch {
                declared: payload_len as usize,
                actual,
            });
        }

        Ok(Self {
            header: Header {
                packet_type,
                flags,
                ttl,
                hop_count,
                payload_len,
                packet_id,
                dest_hint,
                created_at,
            },
            payload: bytes[HEADER_LEN..].to_vec(),
        })
    }

    /// Relay step: decrement the hop budget and increment the hop counter.
    /// Returns `None` when the budget is exhausted.
    pub fn forward(&self) -> Option<Self> {
        if self.header.ttl == 0 {
            return None;
        }
        let mut header = self.header.clone();
        header.ttl -= 1;
        header.hop_count = header.hop_count.saturating_add(1);
        Some(Self {
            header,
            payload: self.payload.clone(),
        })
    }

    /// Age-based expiry, independent of the hop budget.
    pub fn is_expired(&self, now: u64, max_age_secs: u64) -> bool {
        now.saturating_sub(self.header.created_at) > max_age_secs
    }

    pub fn size(&self) -> usize {
        HEADER_LEN + self.payload.len()
    }
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum ProtocolError {
    #[error("frame truncated: {0} bytes")]
    Truncated(usize),
    #[error("bad magic 0x{0:02x}")]
    BadMagic(u8),
    #[error("unsupported version {0}")]
    UnsupportedVersion(u8),
    #[error("unknown packet type 0x{0:02x}")]
    UnknownPacketType(u8),
    #[error("length mismatch: declared {declared}, actual {actual}")]
    LengthMismatch { declared: usize, actual: usize },
    #[error("payload too large: {0} bytes")]
    PayloadTooLarge(usize),
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> Frame {
        Frame::new(
            PacketType::Direct,
            Flags::default().with(Flags::REQUIRES_ACK),
            7,
            DestHint([1, 2, 3, 4, 5, 6, 7, 8]),
            PacketId::new_v7(1_700_000_000_000),
            1_700_000_000,
            b"hello mesh".to_vec(),
        )
        .unwrap()
    }

    #[test]
    fn roundtrip() {
        let frame = sample();
        let encoded = frame.encode();
        assert_eq!(encoded.len(), HEADER_LEN + frame.payload.len());
        let decoded = Frame::decode(&encoded).unwrap();
        assert_eq!(decoded, frame);
    }

    #[test]
    fn rejects_bad_magic() {
        let mut encoded = sample().encode();
        encoded[0] = 0x00;
        assert_eq!(Frame::decode(&encoded), Err(ProtocolError::BadMagic(0)));
    }

    #[test]
    fn rejects_truncated() {
        let encoded = sample().encode();
        assert!(matches!(
            Frame::decode(&encoded[..HEADER_LEN - 1]),
            Err(ProtocolError::Truncated(_))
        ));
    }

    #[test]
    fn rejects_length_mismatch() {
        let mut encoded = sample().encode();
        encoded.push(0xff);
        assert!(matches!(
            Frame::decode(&encoded),
            Err(ProtocolError::LengthMismatch { .. })
        ));
    }

    #[test]
    fn forward_burns_ttl() {
        let frame = sample();
        let next = frame.forward().unwrap();
        assert_eq!(next.header.ttl, 6);
        assert_eq!(next.header.hop_count, 1);
        assert_eq!(next.payload, frame.payload);

        let mut exhausted = frame;
        exhausted.header.ttl = 0;
        assert!(exhausted.forward().is_none());
    }
}
