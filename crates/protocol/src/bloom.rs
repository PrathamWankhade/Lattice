//! Scalable Bloom filter used for anti-entropy sync summaries.
//!
//! A single 256-byte filter holds only ~214 identifiers at a 1% false-positive
//! rate, so a relay queue of a few thousand bundles would saturate it and every
//! sync would degenerate into a full transfer. This implementation appends a
//! new 256-byte layer each time the current one reaches capacity. Layers are
//! never dropped, so the filter has **no false negatives**; once `MAX_LAYERS`
//! is reached the last layer is saturated (more false positives, still safe).

use thiserror::Error;

use crate::ids::PacketId;

pub const LAYER_BYTES: usize = 256;
pub const LAYER_BITS: usize = LAYER_BYTES * 8;
pub const HASHES: u32 = 7;
/// Identifiers per layer before a new layer is appended (~1% FP).
pub const LAYER_CAPACITY: usize = 200;
pub const MAX_LAYERS: usize = 16;

#[derive(Clone, Debug)]
pub struct LayeredBloom {
    layers: Vec<[u8; LAYER_BYTES]>,
    inserted: usize,
}

impl Default for LayeredBloom {
    fn default() -> Self {
        Self::new()
    }
}

impl LayeredBloom {
    pub fn new() -> Self {
        Self {
            layers: vec![[0u8; LAYER_BYTES]],
            inserted: 0,
        }
    }

    pub fn insert(&mut self, id: &PacketId) {
        if self.inserted >= self.layers.len() * LAYER_CAPACITY && self.layers.len() < MAX_LAYERS {
            self.layers.push([0u8; LAYER_BYTES]);
        }
        let (h1, h2) = hash_pair(id);
        let layer = self.layers.last_mut().expect("at least one layer");
        for i in 0..HASHES {
            let bit = bit_index(h1, h2, i);
            layer[bit / 8] |= 1u8 << (bit % 8);
        }
        self.inserted += 1;
    }

    pub fn may_contain(&self, id: &PacketId) -> bool {
        let (h1, h2) = hash_pair(id);
        self.layers.iter().any(|layer| {
            (0..HASHES).all(|i| {
                let bit = bit_index(h1, h2, i);
                layer[bit / 8] & (1u8 << (bit % 8)) != 0
            })
        })
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.layers.len() * LAYER_BYTES);
        for layer in &self.layers {
            out.extend_from_slice(layer);
        }
        out
    }

    pub fn from_bytes(bytes: &[u8]) -> Result<Self, BloomError> {
        if bytes.is_empty() || !bytes.len().is_multiple_of(LAYER_BYTES) {
            return Err(BloomError::BadLength(bytes.len()));
        }
        let count = bytes.len() / LAYER_BYTES;
        if count > MAX_LAYERS {
            return Err(BloomError::TooManyLayers(count));
        }
        let mut layers = Vec::with_capacity(count);
        for chunk in bytes.as_chunks::<LAYER_BYTES>().0 {
            layers.push(*chunk);
        }
        Ok(Self {
            layers,
            inserted: 0,
        })
    }

    pub fn layer_count(&self) -> usize {
        self.layers.len()
    }

    pub fn inserted(&self) -> usize {
        self.inserted
    }

    pub fn byte_len(&self) -> usize {
        self.layers.len() * LAYER_BYTES
    }
}

fn bit_index(h1: u64, h2: u64, i: u32) -> usize {
    (h1.wrapping_add((i as u64).wrapping_mul(h2)) % LAYER_BITS as u64) as usize
}

fn hash_pair(id: &PacketId) -> (u64, u64) {
    let digest = blake3::hash(id.as_bytes());
    let bytes = digest.as_bytes();
    let h1 = u64::from_le_bytes(bytes[..8].try_into().expect("8-byte slice"));
    let h2 = u64::from_le_bytes(bytes[8..16].try_into().expect("8-byte slice")) | 1;
    (h1, h2)
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum BloomError {
    #[error("bloom length {0} is not a positive multiple of {layer_bytes}", layer_bytes = LAYER_BYTES)]
    BadLength(usize),
    #[error("too many bloom layers: {0} (max {max_layers})", max_layers = MAX_LAYERS)]
    TooManyLayers(usize),
}

#[cfg(test)]
mod tests {
    use super::*;

    fn id(n: u64) -> PacketId {
        let mut bytes = [0u8; 16];
        bytes[..8].copy_from_slice(&n.to_be_bytes());
        PacketId(bytes)
    }

    #[test]
    fn no_false_negatives() {
        let mut bloom = LayeredBloom::new();
        let ids: Vec<_> = (0..1_000).map(id).collect();
        for item in &ids {
            bloom.insert(item);
        }
        for item in &ids {
            assert!(bloom.may_contain(item), "false negative for {item}");
        }
        assert!(bloom.layer_count() >= 5);
    }

    #[test]
    fn false_positive_rate_stays_usable() {
        let mut bloom = LayeredBloom::new();
        for n in 0..1_000 {
            bloom.insert(&id(n));
        }
        let mut positives = 0;
        const SAMPLES: u64 = 5_000;
        for n in 1_000_000..1_000_000 + SAMPLES {
            if bloom.may_contain(&id(n)) {
                positives += 1;
            }
        }
        let rate = positives as f64 / SAMPLES as f64;
        assert!(rate < 0.20, "false positive rate too high: {rate}");
    }

    #[test]
    fn serialization_roundtrip() {
        let mut bloom = LayeredBloom::new();
        for n in 0..450 {
            bloom.insert(&id(n));
        }
        let bytes = bloom.to_bytes();
        let restored = LayeredBloom::from_bytes(&bytes).unwrap();
        assert_eq!(restored.layer_count(), bloom.layer_count());
        for n in 0..450 {
            assert!(restored.may_contain(&id(n)));
        }
    }

    #[test]
    fn rejects_bad_length() {
        assert_eq!(
            LayeredBloom::from_bytes(&[0u8; 10]).unwrap_err(),
            BloomError::BadLength(10)
        );
    }
}
