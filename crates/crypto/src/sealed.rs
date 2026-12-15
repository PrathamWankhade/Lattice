//! Sealed-sender envelope.
//!
//! The outer frame exposes only `packet_id`, `dest_hint`, `ttl`, `hop_count`
//! and timestamps. Everything else lives inside an X25519 + ChaCha20-Poly1305
//! ciphertext:
//!
//! ```text
//! | signature (64) | inner header (110) | body |
//! ```
//!
//! The Ed25519 signature covers `packet_id || dest_hint || packet_type ||
//! inner`, so a relay cannot rebind the ciphertext to a different routing
//! header, and the recipient is the only party that needs to verify it. This is
//! why relays never learn the sender's identity and why per-frame signatures
//! are unnecessary.

use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Key, Nonce};
use rand::rngs::OsRng;
use rand::RngCore;
use x25519_dalek::{PublicKey as XPublicKey, StaticSecret};

use mesh_protocol::ids::{DestHint, PacketId, PeerId};
use mesh_protocol::packet::PacketType;

use crate::identity::{verify, CryptoError, Identity, PublicIdentity};

const ENVELOPE_VERSION: u8 = 1;
const SIGNATURE_CONTEXT: &[u8] = b"mesh/sealed/v1";
const KEY_CONTEXT: &str = "mesh/sealed/key/v1";
const INNER_HEADER_LEN: usize = 110;

pub const CONTENT_TEXT: u8 = 1;
pub const CONTENT_RECEIPT: u8 = 2;
pub const CONTENT_MEDIA_KEY: u8 = 3;
/// A sealed provisioning grant. Only the node the grant names can open it.
pub const CONTENT_PROVISION: u8 = 4;
/// A custody acknowledgement carried inside a sealed envelope.
pub const CONTENT_CUSTODY: u8 = 5;

/// Wire form: `ephemeral_pub (32) | nonce (12) | ciphertext`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SealedEnvelope {
    pub ephemeral_pub: [u8; 32],
    pub nonce: [u8; 12],
    pub ciphertext: Vec<u8>,
}

impl SealedEnvelope {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(44 + self.ciphertext.len());
        out.extend_from_slice(&self.ephemeral_pub);
        out.extend_from_slice(&self.nonce);
        out.extend_from_slice(&self.ciphertext);
        out
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        if bytes.len() < 44 {
            return Err(CryptoError::Malformed);
        }
        let mut ephemeral_pub = [0u8; 32];
        ephemeral_pub.copy_from_slice(&bytes[..32]);
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(&bytes[32..44]);
        Ok(Self {
            ephemeral_pub,
            nonce,
            ciphertext: bytes[44..].to_vec(),
        })
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OpenedMessage {
    pub sender: PublicIdentity,
    pub created_at: u64,
    pub content_type: u8,
    pub body: Vec<u8>,
}

/// Seal `body` for `recipient`. The sender's real identity is inside the
/// ciphertext; relays only see `dest_hint`.
#[allow(clippy::too_many_arguments)]
pub fn seal(
    sender: &Identity,
    recipient: &PublicIdentity,
    packet_id: PacketId,
    dest_hint: DestHint,
    packet_type: PacketType,
    content_type: u8,
    body: &[u8],
    created_at: u64,
) -> Result<SealedEnvelope, CryptoError> {
    if recipient.dest_hint() != dest_hint {
        return Err(CryptoError::DestHintMismatch);
    }
    if body.len() > u32::MAX as usize {
        return Err(CryptoError::Malformed);
    }

    let sender_pub = sender.public();
    let mut inner = Vec::with_capacity(INNER_HEADER_LEN + body.len());
    inner.push(ENVELOPE_VERSION);
    inner.extend_from_slice(&sender_pub.ed25519);
    inner.extend_from_slice(&sender_pub.x25519);
    inner.extend_from_slice(&recipient.x25519);
    inner.extend_from_slice(&created_at.to_be_bytes());
    inner.push(content_type);
    inner.extend_from_slice(&(body.len() as u32).to_be_bytes());
    inner.extend_from_slice(body);

    let signature = sender.sign(&signature_scope(packet_id, dest_hint, packet_type, &inner));
    let mut signed = Vec::with_capacity(64 + inner.len());
    signed.extend_from_slice(&signature);
    signed.extend_from_slice(&inner);

    let ephemeral = StaticSecret::random_from_rng(OsRng);
    let ephemeral_pub = XPublicKey::from(&ephemeral);
    let shared = ephemeral.diffie_hellman(&XPublicKey::from(recipient.x25519));
    let key = derive_key(
        shared.as_bytes(),
        ephemeral_pub.as_bytes(),
        &recipient.x25519,
    );

    let cipher = ChaCha20Poly1305::new(Key::from_slice(&key));
    let mut nonce = [0u8; 12];
    OsRng.fill_bytes(&mut nonce);
    let aad = aad(packet_id, dest_hint, packet_type);
    let ciphertext = cipher
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: &signed,
                aad: &aad,
            },
        )
        .map_err(|_| CryptoError::Aead)?;

    Ok(SealedEnvelope {
        ephemeral_pub: ephemeral_pub.to_bytes(),
        nonce,
        ciphertext,
    })
}

/// Open an envelope addressed to `recipient`. Verifies the sender's signature
/// and the destination binding before returning any plaintext.
pub fn open(
    recipient: &Identity,
    packet_id: PacketId,
    dest_hint: DestHint,
    packet_type: PacketType,
    envelope: &SealedEnvelope,
) -> Result<OpenedMessage, CryptoError> {
    if recipient.dest_hint() != dest_hint {
        return Err(CryptoError::DestHintMismatch);
    }
    let recipient_pub = recipient.public();

    let shared = recipient
        .dh_secret()
        .diffie_hellman(&XPublicKey::from(envelope.ephemeral_pub));
    let key = derive_key(
        shared.as_bytes(),
        &envelope.ephemeral_pub,
        &recipient_pub.x25519,
    );
    let cipher = ChaCha20Poly1305::new(Key::from_slice(&key));
    let aad = aad(packet_id, dest_hint, packet_type);
    let signed = cipher
        .decrypt(
            Nonce::from_slice(&envelope.nonce),
            Payload {
                msg: &envelope.ciphertext,
                aad: &aad,
            },
        )
        .map_err(|_| CryptoError::Aead)?;

    if signed.len() < 64 + INNER_HEADER_LEN {
        return Err(CryptoError::Malformed);
    }
    let (signature_bytes, inner) = signed.split_at(64);
    let mut signature = [0u8; 64];
    signature.copy_from_slice(signature_bytes);

    let version = inner[0];
    if version != ENVELOPE_VERSION {
        return Err(CryptoError::UnsupportedVersion(version));
    }
    let mut sender_ed = [0u8; 32];
    sender_ed.copy_from_slice(&inner[1..33]);
    let mut sender_x = [0u8; 32];
    sender_x.copy_from_slice(&inner[33..65]);
    let recipient_x = &inner[65..97];
    if recipient_x != &recipient_pub.x25519[..] {
        return Err(CryptoError::RecipientMismatch);
    }
    let created_at = u64::from_be_bytes(inner[97..105].try_into().expect("8-byte slice"));
    let content_type = inner[105];
    let body_len = u32::from_be_bytes(inner[106..110].try_into().expect("4-byte slice")) as usize;
    if inner.len() != INNER_HEADER_LEN + body_len {
        return Err(CryptoError::Malformed);
    }
    let body = inner[INNER_HEADER_LEN..].to_vec();

    if !verify(
        &PeerId(sender_ed),
        &signature_scope(packet_id, dest_hint, packet_type, inner),
        &signature,
    ) {
        return Err(CryptoError::BadSignature);
    }

    Ok(OpenedMessage {
        sender: PublicIdentity {
            ed25519: sender_ed,
            x25519: sender_x,
        },
        created_at,
        content_type,
        body,
    })
}

fn signature_scope(
    packet_id: PacketId,
    dest_hint: DestHint,
    packet_type: PacketType,
    inner: &[u8],
) -> Vec<u8> {
    let mut out = Vec::with_capacity(SIGNATURE_CONTEXT.len() + 25 + inner.len());
    out.extend_from_slice(SIGNATURE_CONTEXT);
    out.extend_from_slice(packet_id.as_bytes());
    out.extend_from_slice(&dest_hint.0);
    out.push(packet_type.as_u8());
    out.extend_from_slice(inner);
    out
}

fn aad(packet_id: PacketId, dest_hint: DestHint, packet_type: PacketType) -> Vec<u8> {
    let mut out = Vec::with_capacity(25);
    out.extend_from_slice(packet_id.as_bytes());
    out.extend_from_slice(&dest_hint.0);
    out.push(packet_type.as_u8());
    out
}

fn derive_key(shared: &[u8; 32], ephemeral_pub: &[u8; 32], recipient_pub: &[u8; 32]) -> [u8; 32] {
    let mut material = Vec::with_capacity(96);
    material.extend_from_slice(shared);
    material.extend_from_slice(ephemeral_pub);
    material.extend_from_slice(recipient_pub);
    blake3::derive_key(KEY_CONTEXT, &material)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn identities() -> (Identity, Identity, Identity) {
        (
            Identity::from_seeds([11u8; 32], [12u8; 32]),
            Identity::from_seeds([21u8; 32], [22u8; 32]),
            Identity::from_seeds([31u8; 32], [32u8; 32]),
        )
    }

    fn sealed_for_bob() -> (Identity, Identity, PacketId, DestHint, SealedEnvelope) {
        let (alice, bob, _carol) = identities();
        let packet_id = PacketId::new_v7(1_700_000_000_000);
        let dest_hint = bob.dest_hint();
        let envelope = seal(
            &alice,
            &bob.public(),
            packet_id,
            dest_hint,
            PacketType::Direct,
            CONTENT_TEXT,
            b"offline hello",
            1_700_000_000,
        )
        .unwrap();
        (alice, bob, packet_id, dest_hint, envelope)
    }

    #[test]
    fn roundtrip() {
        let (alice, bob, packet_id, dest_hint, envelope) = sealed_for_bob();
        let opened = open(&bob, packet_id, dest_hint, PacketType::Direct, &envelope).unwrap();
        assert_eq!(opened.body, b"offline hello");
        assert_eq!(opened.sender, alice.public());
        assert_eq!(opened.content_type, CONTENT_TEXT);
        assert_eq!(opened.created_at, 1_700_000_000);
    }

    #[test]
    fn wrong_recipient_cannot_open() {
        let (_alice, bob, packet_id, dest_hint, envelope) = sealed_for_bob();
        let (_a, _b, carol) = identities();
        let result = open(&carol, packet_id, dest_hint, PacketType::Direct, &envelope);
        // Carol's hint differs, so this fails before AEAD; force the AEAD path
        // by using a matching hint to prove the ciphertext is bound to Bob.
        assert_eq!(result, Err(CryptoError::DestHintMismatch));

        let forged_hint = carol.dest_hint();
        let result = open(
            &carol,
            packet_id,
            forged_hint,
            PacketType::Direct,
            &envelope,
        );
        assert_eq!(result, Err(CryptoError::Aead));
        let _ = bob;
    }

    #[test]
    fn tampered_ciphertext_fails() {
        let (_alice, bob, packet_id, dest_hint, mut envelope) = sealed_for_bob();
        envelope.ciphertext[0] ^= 0xff;
        assert_eq!(
            open(&bob, packet_id, dest_hint, PacketType::Direct, &envelope),
            Err(CryptoError::Aead)
        );
    }

    #[test]
    fn packet_id_is_bound_to_ciphertext() {
        let (_alice, bob, _packet_id, dest_hint, envelope) = sealed_for_bob();
        let other = PacketId::new_v7(1_700_000_000_001);
        assert_eq!(
            open(&bob, other, dest_hint, PacketType::Direct, &envelope),
            Err(CryptoError::Aead)
        );
    }

    #[test]
    fn seal_rejects_wrong_hint() {
        let (alice, bob, _carol) = identities();
        let result = seal(
            &alice,
            &bob.public(),
            PacketId::new_v7(1),
            DestHint([0u8; 8]),
            PacketType::Direct,
            CONTENT_TEXT,
            b"x",
            1,
        );
        assert_eq!(result, Err(CryptoError::DestHintMismatch));
    }

    #[test]
    fn envelope_codec_roundtrip() {
        let (_alice, _bob, _packet_id, _dest_hint, envelope) = sealed_for_bob();
        let decoded = SealedEnvelope::decode(&envelope.encode()).unwrap();
        assert_eq!(decoded, envelope);
    }
}
