//! Anti-entropy sync summary exchanged when two nodes connect.

use thiserror::Error;

use crate::bloom::{BloomError, LayeredBloom, LAYER_BYTES};

#[derive(Clone, Debug)]
pub struct SyncSummary {
    pub bloom: LayeredBloom,
    /// Number of bundles the sender holds. Useful for telemetry and for
    /// deciding whether a full IBLT exchange is worth negotiating.
    pub bundle_count: u32,
}

impl SyncSummary {
    pub fn new(bloom: LayeredBloom, bundle_count: usize) -> Self {
        Self {
            bloom,
            bundle_count: bundle_count.min(u32::MAX as usize) as u32,
        }
    }

    pub fn encode(&self) -> Vec<u8> {
        let bloom = self.bloom.to_bytes();
        let mut out = Vec::with_capacity(4 + bloom.len());
        out.extend_from_slice(&self.bundle_count.to_be_bytes());
        out.extend_from_slice(&bloom);
        out
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, SyncError> {
        if bytes.len() < 4 + LAYER_BYTES {
            return Err(SyncError::Truncated(bytes.len()));
        }
        let bundle_count = u32::from_be_bytes(bytes[..4].try_into().expect("4-byte slice"));
        let bloom = LayeredBloom::from_bytes(&bytes[4..])?;
        Ok(Self {
            bloom,
            bundle_count,
        })
    }

    pub fn encoded_len(&self) -> usize {
        4 + self.bloom.byte_len()
    }
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum SyncError {
    #[error("sync summary truncated: {0} bytes")]
    Truncated(usize),
    #[error(transparent)]
    Bloom(#[from] BloomError),
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ids::PacketId;

    #[test]
    fn roundtrip() {
        let mut bloom = LayeredBloom::new();
        for n in 0..300u64 {
            bloom.insert(&PacketId::new_v7(1_700_000_000_000 + n));
        }
        let summary = SyncSummary::new(bloom, 300);
        let bytes = summary.encode();
        let decoded = SyncSummary::decode(&bytes).unwrap();
        assert_eq!(decoded.bundle_count, 300);
        assert_eq!(decoded.bloom.layer_count(), summary.bloom.layer_count());
        assert_eq!(decoded.encoded_len(), bytes.len());
    }

    #[test]
    fn rejects_short_summary() {
        assert!(matches!(
            SyncSummary::decode(&[0u8; 10]),
            Err(SyncError::Truncated(10))
        ));
    }
}
