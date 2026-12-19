//! Presence beacons — signed, unencrypted announcements broadcast to peers.
//!
//! A presence beacon lets nearby devices learn each other's public keys and
//! nickname without a prior connection. The Ed25519 signature binds the beacon
//! to the routing header (packet_id + dest_hint + packet_type), so a relay
//! cannot rebind it, and any device can verify authenticity.
//!
//! Wire format:
//!   | signature (64) | sender_ed (32) | sender_x (32) |
//!   | nickname_len (1) | nickname (n) | timestamp_ms (8) |

use crate::identity::{verify, CryptoError, Identity, PublicIdentity};
use mesh_protocol::ids::{DestHint, PacketId, PeerId};

const PRESENCE_CONTEXT: &[u8] = b"mesh/presence/v1";

/// A signed presence beacon. Unencrypted — public keys and nickname are meant
/// to be discoverable by anyone within radio range.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PresenceBeacon {
    pub sender_ed: [u8; 32],
    pub sender_x: [u8; 32],
    pub nickname: String,
    pub timestamp_ms: u64,
    pub signature: [u8; 64],
}

impl PresenceBeacon {
    /// Sign and serialize a presence beacon for broadcast.
    pub fn sign_and_encode(
        sender: &Identity,
        nickname: &str,
        packet_id: PacketId,
        dest_hint: DestHint,
        packet_type: u8,
        timestamp_ms: u64,
    ) -> Result<Vec<u8>, CryptoError> {
        if nickname.len() > 255 {
            return Err(CryptoError::Malformed);
        }

        let sender_pub = sender.public();

        // Build the unsigned beacon body
        let mut body = Vec::with_capacity(32 + 32 + 1 + nickname.len() + 8);
        body.extend_from_slice(&sender_pub.ed25519);
        body.extend_from_slice(&sender_pub.x25519);
        body.push(nickname.len() as u8);
        body.extend_from_slice(nickname.as_bytes());
        body.extend_from_slice(&timestamp_ms.to_be_bytes());

        // Signature covers packet_id || dest_hint || packet_type || body
        let mut sig_input = Vec::with_capacity(PRESENCE_CONTEXT.len() + 16 + 8 + 1 + body.len());
        sig_input.extend_from_slice(PRESENCE_CONTEXT);
        sig_input.extend_from_slice(packet_id.as_bytes());
        sig_input.extend_from_slice(&dest_hint.0);
        sig_input.push(packet_type);
        sig_input.extend_from_slice(&body);

        let signature = sender.sign(&sig_input);

        let mut out = Vec::with_capacity(64 + body.len());
        out.extend_from_slice(&signature);
        out.extend_from_slice(&body);
        Ok(out)
    }

    /// Parse and verify a presence beacon. Returns the sender's public identity
    /// and nickname if the signature is valid.
    pub fn verify_and_decode(
        bytes: &[u8],
        packet_id: PacketId,
        dest_hint: DestHint,
        packet_type: u8,
    ) -> Result<(PublicIdentity, String, u64), CryptoError> {
        if bytes.len() < 64 + 32 + 32 + 1 + 8 {
            return Err(CryptoError::Malformed);
        }

        let (signature_bytes, body) = bytes.split_at(64);
        let mut signature = [0u8; 64];
        signature.copy_from_slice(signature_bytes);

        let sender_ed: [u8; 32] = body[0..32].try_into().map_err(|_| CryptoError::Malformed)?;
        let sender_x: [u8; 32] = body[32..64]
            .try_into()
            .map_err(|_| CryptoError::Malformed)?;
        let nickname_len = body[64] as usize;
        if body.len() < 65 + nickname_len + 8 {
            return Err(CryptoError::Malformed);
        }
        let nickname = std::str::from_utf8(&body[65..65 + nickname_len])
            .map_err(|_| CryptoError::Malformed)?
            .to_string();
        let timestamp_ms = u64::from_be_bytes(
            body[65 + nickname_len..65 + nickname_len + 8]
                .try_into()
                .map_err(|_| CryptoError::Malformed)?,
        );

        // Reconstruct the signature input
        let mut sig_input = Vec::with_capacity(PRESENCE_CONTEXT.len() + 16 + 8 + 1 + body.len());
        sig_input.extend_from_slice(PRESENCE_CONTEXT);
        sig_input.extend_from_slice(packet_id.as_bytes());
        sig_input.extend_from_slice(&dest_hint.0);
        sig_input.push(packet_type);
        sig_input.extend_from_slice(body);

        let sender = PublicIdentity {
            ed25519: sender_ed,
            x25519: sender_x,
        };
        if !verify(&PeerId(sender_ed), &sig_input, &signature) {
            return Err(CryptoError::BadSignature);
        }

        Ok((sender, nickname, timestamp_ms))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::identity::Identity;
    use mesh_protocol::packet::PacketType;

    #[test]
    fn presence_beacon_sign_and_verify() {
        let alice = Identity::from_seeds([1u8; 32], [2u8; 32]);
        let packet_id = PacketId::new_v7(1_700_000_000_000);
        let dest_hint = DestHint::broadcast();
        let nickname = "alice".to_string();

        let encoded = PresenceBeacon::sign_and_encode(
            &alice,
            &nickname,
            packet_id,
            dest_hint,
            PacketType::Presence.as_u8(),
            1_700_000_000_000,
        )
        .unwrap();

        let (sender, nick, ts) = PresenceBeacon::verify_and_decode(
            &encoded,
            packet_id,
            dest_hint,
            PacketType::Presence.as_u8(),
        )
        .unwrap();

        assert_eq!(sender, alice.public());
        assert_eq!(nick, nickname);
        assert_eq!(ts, 1_700_000_000_000);
    }

    #[test]
    fn presence_beacon_rejects_tampered() {
        let alice = Identity::from_seeds([1u8; 32], [2u8; 32]);
        let packet_id = PacketId::new_v7(1_700_000_000_000);
        let dest_hint = DestHint::broadcast();

        let encoded = PresenceBeacon::sign_and_encode(
            &alice,
            "alice",
            packet_id,
            dest_hint,
            PacketType::Presence.as_u8(),
            1_700_000_000_000,
        )
        .unwrap();

        // Tamper with the nickname
        let mut tampered = encoded.clone();
        tampered[65] ^= 0xff;

        let result = PresenceBeacon::verify_and_decode(
            &tampered,
            packet_id,
            dest_hint,
            PacketType::Presence.as_u8(),
        );
        assert!(result.is_err());

        // Tamper with packet_id (signature scope includes it)
        let wrong_id = PacketId::new_v7(1_700_000_000_001);
        let result = PresenceBeacon::verify_and_decode(
            &encoded,
            wrong_id,
            dest_hint,
            PacketType::Presence.as_u8(),
        );
        assert!(result.is_err());
    }
}
