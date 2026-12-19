//! Ed25519 signing identity + X25519 static Diffie-Hellman key.

use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use rand::rngs::OsRng;
use thiserror::Error;
use x25519_dalek::{PublicKey as XPublicKey, StaticSecret};

use mesh_protocol::ids::{DestHint, PeerId};

/// Public half of a peer identity. Safe to publish in presence beacons.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PublicIdentity {
    pub ed25519: [u8; 32],
    pub x25519: [u8; 32],
}

impl PublicIdentity {
    pub fn peer_id(&self) -> PeerId {
        PeerId(self.ed25519)
    }

    pub fn dest_hint(&self) -> DestHint {
        DestHint::of(&self.peer_id())
    }
}

/// Secret identity. The Ed25519 key is the canonical peer ID; the X25519 key
/// receives sealed messages.
pub struct Identity {
    signing: SigningKey,
    dh: StaticSecret,
}

impl Identity {
    pub fn generate() -> Self {
        let mut rng = OsRng;
        Self {
            signing: SigningKey::generate(&mut rng),
            dh: StaticSecret::random_from_rng(OsRng),
        }
    }

    /// Reconstruct from raw seeds. On device these seeds come from app-private
    /// SQLite storage or an explicit recovery-code restore.
    pub fn from_seeds(ed25519_seed: [u8; 32], x25519_seed: [u8; 32]) -> Self {
        Self {
            signing: SigningKey::from_bytes(&ed25519_seed),
            dh: StaticSecret::from(x25519_seed),
        }
    }

    pub fn public(&self) -> PublicIdentity {
        PublicIdentity {
            ed25519: self.signing.verifying_key().to_bytes(),
            x25519: XPublicKey::from(&self.dh).to_bytes(),
        }
    }

    pub fn peer_id(&self) -> PeerId {
        PeerId(self.public().ed25519)
    }

    pub fn dest_hint(&self) -> DestHint {
        DestHint::of(&self.peer_id())
    }

    pub fn sign(&self, message: &[u8]) -> [u8; 64] {
        self.signing.sign(message).to_bytes()
    }

    pub fn dh_secret(&self) -> &StaticSecret {
        &self.dh
    }

    /// Export raw seeds for backup/recovery. Callers must treat the returned
    /// buffers as secret key material and zeroize them when finished.
    pub fn seeds(&self) -> ([u8; 32], [u8; 32]) {
        (self.signing.to_bytes(), self.dh.to_bytes())
    }
}

/// Verify a detached Ed25519 signature against a peer ID.
pub fn verify(peer: &PeerId, message: &[u8], signature: &[u8; 64]) -> bool {
    let Ok(verifying) = VerifyingKey::from_bytes(&peer.0) else {
        return false;
    };
    verifying
        .verify(message, &Signature::from_bytes(signature))
        .is_ok()
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum CryptoError {
    #[error("aead authentication failed")]
    Aead,
    #[error("invalid key material")]
    Key,
    #[error("signature verification failed")]
    BadSignature,
    #[error("recipient mismatch")]
    RecipientMismatch,
    #[error("destination hint does not match recipient")]
    DestHintMismatch,
    #[error("malformed envelope")]
    Malformed,
    #[error("unsupported envelope version {0}")]
    UnsupportedVersion(u8),
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sign_and_verify() {
        let alice = Identity::from_seeds([1u8; 32], [2u8; 32]);
        let message = b"signed presence beacon";
        let signature = alice.sign(message);
        assert!(verify(&alice.peer_id(), message, &signature));
        assert!(!verify(&alice.peer_id(), b"different", &signature));
    }

    #[test]
    fn seeds_roundtrip() {
        let alice = Identity::from_seeds([3u8; 32], [4u8; 32]);
        let (ed, x) = alice.seeds();
        let restored = Identity::from_seeds(ed, x);
        assert_eq!(alice.public(), restored.public());
    }

    #[test]
    fn dest_hint_matches_public_identity() {
        let alice = Identity::generate();
        assert_eq!(alice.dest_hint(), alice.public().dest_hint());
    }
}
