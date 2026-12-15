//! Custody transfer receipts.
//!
//! A relay that accepts custody of a bundle signs a compact receipt. The receipt
//! is broadcast rather than sealed because the previous custodian's identity is
//! sealed and therefore unknown; anyone can verify the signature, which is what
//! makes the transfer auditable without revealing the sender.

use crate::identity::{verify, CryptoError, Identity, PublicIdentity};
use mesh_protocol::ids::{PacketId, PeerId};

const CUSTODY_CONTEXT: &[u8] = b"mesh/custody/v1";
/// packet_id (16) + custodian_ed (32) + custodian_x (32) + timestamp (8) + sig (64)
const RECEIPT_LEN: usize = 16 + 32 + 32 + 8 + 64;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CustodyReceipt {
    pub packet_id: PacketId,
    pub custodian: PublicIdentity,
    pub timestamp: u64,
    pub signature: [u8; 64],
}

impl CustodyReceipt {
    pub fn sign(identity: &Identity, packet_id: PacketId, timestamp: u64) -> Self {
        let custodian = identity.public();
        let signature = identity.sign(&scope(packet_id, &custodian, timestamp));
        Self {
            packet_id,
            custodian,
            timestamp,
            signature,
        }
    }

    pub fn verify(&self) -> bool {
        verify(
            &PeerId(self.custodian.ed25519),
            &scope(self.packet_id, &self.custodian, self.timestamp),
            &self.signature,
        )
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(RECEIPT_LEN);
        out.extend_from_slice(self.packet_id.as_bytes());
        out.extend_from_slice(&self.custodian.ed25519);
        out.extend_from_slice(&self.custodian.x25519);
        out.extend_from_slice(&self.timestamp.to_be_bytes());
        out.extend_from_slice(&self.signature);
        out
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        if bytes.len() != RECEIPT_LEN {
            return Err(CryptoError::Malformed);
        }
        let packet_id = PacketId::from_slice(&bytes[..16]).ok_or(CryptoError::Malformed)?;
        let mut custodian_ed = [0u8; 32];
        custodian_ed.copy_from_slice(&bytes[16..48]);
        let mut custodian_x = [0u8; 32];
        custodian_x.copy_from_slice(&bytes[48..80]);
        let timestamp = u64::from_be_bytes(bytes[80..88].try_into().expect("8-byte slice"));
        let mut signature = [0u8; 64];
        signature.copy_from_slice(&bytes[88..152]);
        Ok(Self {
            packet_id,
            custodian: PublicIdentity {
                ed25519: custodian_ed,
                x25519: custodian_x,
            },
            timestamp,
            signature,
        })
    }
}

fn scope(packet_id: PacketId, custodian: &PublicIdentity, timestamp: u64) -> Vec<u8> {
    let mut out = Vec::with_capacity(CUSTODY_CONTEXT.len() + 16 + 64 + 8);
    out.extend_from_slice(CUSTODY_CONTEXT);
    out.extend_from_slice(packet_id.as_bytes());
    out.extend_from_slice(&custodian.ed25519);
    out.extend_from_slice(&custodian.x25519);
    out.extend_from_slice(&timestamp.to_be_bytes());
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn receipt_roundtrips_and_verifies() {
        let relay = Identity::from_seeds([5u8; 32], [6u8; 32]);
        let packet_id = PacketId::new_v7(1_700_000_000_000);
        let receipt = CustodyReceipt::sign(&relay, packet_id, 1_700_000_000);
        assert!(receipt.verify());
        let decoded = CustodyReceipt::decode(&receipt.encode()).unwrap();
        assert_eq!(decoded, receipt);
        assert!(decoded.verify());
    }

    #[test]
    fn tampering_breaks_the_signature() {
        let relay = Identity::from_seeds([5u8; 32], [6u8; 32]);
        let mut receipt = CustodyReceipt::sign(&relay, PacketId::new_v7(1), 10);
        receipt.timestamp = 11;
        assert!(!receipt.verify());
    }

    #[test]
    fn rejects_wrong_length() {
        assert!(CustodyReceipt::decode(&[0u8; 10]).is_err());
    }
}
