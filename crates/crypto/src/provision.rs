//! Provisioning: enrolling a factory-fresh node into a mesh.
//!
//! A node that has never been enrolled has no place in the mesh. It generates
//! an Ed25519/X25519 key pair on first boot and advertises a
//! [`ProvisionInvite`]: a self-signed statement of that pair.
//!
//! The signature proves the advertiser holds the private key. It does *not*
//! prove *who* the advertiser is — that comes from the out-of-band safety
//! number the user compares, exactly as it does for a peer met over the mesh.
//! This is the same trust model the rest of Lattice uses: TOFU plus an
//! explicit human verification step.
//!
//! The enrolling phone issues a [`ProvisionGrant`]: a signed statement binding
//! that identity to a network, a role and a resource budget. The grant is
//! sealed to the node's X25519 key, so a DTN intermediary can relay it and
//! only the node can open it. The node answers with a [`ProvisionAck`],
//! proving it installed the grant and still holds the key.
//!
//! Nothing here trusts the Bluetooth MAC address, and nothing here lets a
//! provisioner mint keys for a node it has not physically met.

use mesh_protocol::ids::{DestHint, PacketId, PeerId};
use mesh_protocol::packet::PacketType;
use thiserror::Error;

use crate::identity::{verify, CryptoError, Identity, PublicIdentity};
use crate::sealed::{open as open_sealed, seal, SealedEnvelope, CONTENT_PROVISION};

/// Wire version shared by every provisioning structure.
pub const PROVISION_VERSION: u8 = 1;

/// Longest model string carried in an invite.
pub const MAX_MODEL_LEN: usize = 32;

/// Trust level for a peer seen for the first time.
pub const TRUST_TOFU: i64 = 1;
/// Trust level for a peer whose safety number was confirmed out of band.
pub const TRUST_VERIFIED: i64 = 2;
/// Trust level for a peer this device successfully enrolled.
pub const TRUST_PROVISIONED: i64 = 3;

/// Capability bits carried in a [`ProvisionGrant`].
pub mod role {
    /// May forward bundles for other nodes (a DTN relay).
    pub const RELAY: u32 = 1 << 0;
    /// May persist bundles belonging to other nodes.
    pub const STORE: u32 = 1 << 1;
    /// May emit signed presence beacons.
    pub const ANNOUNCE: u32 = 1 << 2;
    /// May receive sealed direct messages.
    pub const ACCEPT_DIRECT: u32 = 1 << 3;
    /// Every capability.
    pub const ALL: u32 = RELAY | STORE | ANNOUNCE | ACCEPT_DIRECT;
}

const INVITE_CONTEXT: &[u8] = b"mesh/provision/invite/v1";
const GRANT_CONTEXT: &[u8] = b"mesh/provision/grant/v1";
const ACK_CONTEXT: &[u8] = b"mesh/provision/ack/v1";

const NETWORK_CONTEXT: &[u8] = b"mesh/network/v1";
const FACTORY_TAG_CONTEXT: &[u8] = b"mesh/provision/factory-tag/v1";

/// Tag byte that prefixes a cleartext provisioning payload.
pub const TAG_INVITE: u8 = 0x01;
/// Tag byte that prefixes a sealed provisioning payload.
pub const TAG_GRANT: u8 = 0x02;
/// Tag byte that prefixes a signed provisioning acknowledgement.
pub const TAG_ACK: u8 = 0x03;

/// Errors raised while enrolling a node.
#[derive(Debug, Error, PartialEq, Eq)]
pub enum ProvisionError {
    #[error(transparent)]
    Crypto(#[from] CryptoError),
    #[error("grant is addressed to a different node")]
    WrongRecipient,
    #[error("grant expired at {0}")]
    Expired(u64),
    #[error("grant was issued by a different authority")]
    AuthorityMismatch,
    #[error("network id mismatch")]
    NetworkMismatch,
}

/// A factory-fresh node advertising the keys it just generated.
///
/// Wire form:
/// ```text
/// | version (1) | ed25519 (32) | x25519 (32) | factory_tag (8) |
/// | model_len (1) | model (n) | signature (64) |
/// ```
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProvisionInvite {
    pub ed25519: [u8; 32],
    pub x25519: [u8; 32],
    /// Device-specific serial tag, so two nodes with identical keys can still
    /// be told apart in the UI.
    pub factory_tag: [u8; 8],
    pub model: String,
    pub signature: [u8; 64],
}

impl ProvisionInvite {
    /// Sign an invite with the node's own identity key.
    pub fn sign(identity: &Identity, factory_tag: [u8; 8], model: &str) -> Self {
        let public = identity.public();
        let mut model_bytes = model.as_bytes().to_vec();
        model_bytes.truncate(MAX_MODEL_LEN);

        let mut scope = Vec::with_capacity(INVITE_CONTEXT.len() + 82 + model_bytes.len());
        scope.extend_from_slice(INVITE_CONTEXT);
        scope.push(PROVISION_VERSION);
        scope.extend_from_slice(&public.ed25519);
        scope.extend_from_slice(&public.x25519);
        scope.extend_from_slice(&factory_tag);
        scope.push(model_bytes.len() as u8);
        scope.extend_from_slice(&model_bytes);

        Self {
            ed25519: public.ed25519,
            x25519: public.x25519,
            factory_tag,
            model: String::from_utf8_lossy(&model_bytes).into_owned(),
            signature: identity.sign(&scope),
        }
    }

    /// Verify the self-signature and decode an invite.
    pub fn verify_and_decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        let mut r = Reader::new(bytes);
        let version = r.u8()?;
        if version != PROVISION_VERSION {
            return Err(CryptoError::UnsupportedVersion(version));
        }
        let ed25519 = r.array32()?;
        let x25519 = r.array32()?;
        let factory_tag = r.array8()?;
        let model_len = r.u8()? as usize;
        let model_bytes = r.take(model_len)?;
        let signature = r.array64()?;
        r.finish()?;

        let mut scope = Vec::with_capacity(INVITE_CONTEXT.len() + 82 + model_len);
        scope.extend_from_slice(INVITE_CONTEXT);
        scope.push(version);
        scope.extend_from_slice(&ed25519);
        scope.extend_from_slice(&x25519);
        scope.extend_from_slice(&factory_tag);
        scope.push(model_len as u8);
        scope.extend_from_slice(model_bytes);

        if !verify(&PeerId(ed25519), &scope, &signature) {
            return Err(CryptoError::BadSignature);
        }

        Ok(Self {
            ed25519,
            x25519,
            factory_tag,
            model: String::from_utf8_lossy(model_bytes).into_owned(),
            signature,
        })
    }

    pub fn encode(&self) -> Vec<u8> {
        let model_bytes = self.model.as_bytes();
        let mut out = Vec::with_capacity(86 + model_bytes.len());
        out.push(PROVISION_VERSION);
        out.extend_from_slice(&self.ed25519);
        out.extend_from_slice(&self.x25519);
        out.extend_from_slice(&self.factory_tag);
        out.push(model_bytes.len() as u8);
        out.extend_from_slice(model_bytes);
        out.extend_from_slice(&self.signature);
        out
    }

    /// The public identity this invite announces.
    pub fn public_identity(&self) -> PublicIdentity {
        PublicIdentity {
            ed25519: self.ed25519,
            x25519: self.x25519,
        }
    }

    /// The routing hint a sealed payload for this node must use.
    pub fn dest_hint(&self) -> DestHint {
        DestHint::of(&PeerId(self.ed25519))
    }
}

/// A signed statement binding a node identity to a network and a role.
///
/// Wire form:
/// ```text
/// | version (1) | grant_id (16) | network_id (16) | node_ed (32) | node_x (32) |
/// | role_flags (4) | ttl_secs (4) | storage_bytes (4) | issued_at (8) |
/// | expires_at (8) | granted_by (32) | signature (64) |
/// ```
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProvisionGrant {
    pub grant_id: [u8; 16],
    pub network_id: [u8; 16],
    pub node_ed25519: [u8; 32],
    pub node_x25519: [u8; 32],
    pub role_flags: u32,
    /// Maximum age, in seconds, of bundles the node may hold for other nodes.
    pub ttl_secs: u32,
    /// Byte budget the node may spend storing bundles for other nodes.
    pub storage_bytes: u32,
    pub issued_at: u64,
    pub expires_at: u64,
    /// Ed25519 public key of the peer that issued this grant.
    pub granted_by: [u8; 32],
    pub signature: [u8; 64],
}

impl ProvisionGrant {
    /// Issue a grant. `grant_id` is derived deterministically so the same
    /// enrollment always produces the same identifier.
    #[allow(clippy::too_many_arguments)]
    pub fn issue(
        provisioner: &Identity,
        node_ed25519: [u8; 32],
        node_x25519: [u8; 32],
        network_id: [u8; 16],
        role_flags: u32,
        ttl_secs: u32,
        storage_bytes: u32,
        issued_at: u64,
        expires_at: u64,
    ) -> Self {
        let provisioner_ed = provisioner.public().ed25519;
        let grant_id = PacketId::derive(
            b"mesh/provision/grant",
            &[
                &node_ed25519,
                &provisioner_ed,
                &issued_at.to_be_bytes(),
            ],
        )
        .0;

        let mut body = Vec::with_capacity(157);
        body.push(PROVISION_VERSION);
        body.extend_from_slice(&grant_id);
        body.extend_from_slice(&network_id);
        body.extend_from_slice(&node_ed25519);
        body.extend_from_slice(&node_x25519);
        body.extend_from_slice(&role_flags.to_be_bytes());
        body.extend_from_slice(&ttl_secs.to_be_bytes());
        body.extend_from_slice(&storage_bytes.to_be_bytes());
        body.extend_from_slice(&issued_at.to_be_bytes());
        body.extend_from_slice(&expires_at.to_be_bytes());
        body.extend_from_slice(&provisioner_ed);

        let mut scope = Vec::with_capacity(GRANT_CONTEXT.len() + body.len());
        scope.extend_from_slice(GRANT_CONTEXT);
        scope.extend_from_slice(&body);

        Self {
            grant_id,
            network_id,
            node_ed25519,
            node_x25519,
            role_flags,
            ttl_secs,
            storage_bytes,
            issued_at,
            expires_at,
            granted_by: provisioner_ed,
            signature: provisioner.sign(&scope),
        }
    }

    /// Verify the issuer's signature and decode a grant.
    pub fn verify_and_decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        let mut r = Reader::new(bytes);
        let version = r.u8()?;
        if version != PROVISION_VERSION {
            return Err(CryptoError::UnsupportedVersion(version));
        }
        let grant_id = r.array16()?;
        let network_id = r.array16()?;
        let node_ed25519 = r.array32()?;
        let node_x25519 = r.array32()?;
        let role_flags = r.u32()?;
        let ttl_secs = r.u32()?;
        let storage_bytes = r.u32()?;
        let issued_at = r.u64()?;
        let expires_at = r.u64()?;
        let granted_by = r.array32()?;
        let signature = r.array64()?;
        r.finish()?;

        let mut body = Vec::with_capacity(157);
        body.push(version);
        body.extend_from_slice(&grant_id);
        body.extend_from_slice(&network_id);
        body.extend_from_slice(&node_ed25519);
        body.extend_from_slice(&node_x25519);
        body.extend_from_slice(&role_flags.to_be_bytes());
        body.extend_from_slice(&ttl_secs.to_be_bytes());
        body.extend_from_slice(&storage_bytes.to_be_bytes());
        body.extend_from_slice(&issued_at.to_be_bytes());
        body.extend_from_slice(&expires_at.to_be_bytes());
        body.extend_from_slice(&granted_by);

        let mut scope = Vec::with_capacity(GRANT_CONTEXT.len() + body.len());
        scope.extend_from_slice(GRANT_CONTEXT);
        scope.extend_from_slice(&body);

        if !verify(&PeerId(granted_by), &scope, &signature) {
            return Err(CryptoError::BadSignature);
        }

        Ok(Self {
            grant_id,
            network_id,
            node_ed25519,
            node_x25519,
            role_flags,
            ttl_secs,
            storage_bytes,
            issued_at,
            expires_at,
            granted_by,
            signature,
        })
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(221);
        out.push(PROVISION_VERSION);
        out.extend_from_slice(&self.grant_id);
        out.extend_from_slice(&self.network_id);
        out.extend_from_slice(&self.node_ed25519);
        out.extend_from_slice(&self.node_x25519);
        out.extend_from_slice(&self.role_flags.to_be_bytes());
        out.extend_from_slice(&self.ttl_secs.to_be_bytes());
        out.extend_from_slice(&self.storage_bytes.to_be_bytes());
        out.extend_from_slice(&self.issued_at.to_be_bytes());
        out.extend_from_slice(&self.expires_at.to_be_bytes());
        out.extend_from_slice(&self.granted_by);
        out.extend_from_slice(&self.signature);
        out
    }

    /// True when `now` is outside the validity window.
    pub fn is_expired(&self, now: u64) -> bool {
        now > self.expires_at
    }

    /// True when the grant names this node.
    pub fn is_for(&self, ed25519: &[u8; 32], x25519: &[u8; 32]) -> bool {
        &self.node_ed25519 == ed25519 && &self.node_x25519 == x25519
    }

    /// The public identity of the node this grant was issued to.
    pub fn node_identity(&self) -> PublicIdentity {
        PublicIdentity {
            ed25519: self.node_ed25519,
            x25519: self.node_x25519,
        }
    }
}

/// A node's signed acknowledgement that it installed a grant.
///
/// Wire form:
/// ```text
/// | version (1) | grant_id (16) | node_ed (32) | issued_at (8) | signature (64) |
/// ```
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProvisionAck {
    pub grant_id: [u8; 16],
    pub node_ed25519: [u8; 32],
    pub issued_at: u64,
    pub signature: [u8; 64],
}

impl ProvisionAck {
    /// Acknowledge a grant with the node's own identity key.
    pub fn sign(node: &Identity, grant_id: [u8; 16], issued_at: u64) -> Self {
        let node_ed = node.public().ed25519;
        let mut body = Vec::with_capacity(57);
        body.push(PROVISION_VERSION);
        body.extend_from_slice(&grant_id);
        body.extend_from_slice(&node_ed);
        body.extend_from_slice(&issued_at.to_be_bytes());

        let mut scope = Vec::with_capacity(ACK_CONTEXT.len() + body.len());
        scope.extend_from_slice(ACK_CONTEXT);
        scope.extend_from_slice(&body);

        Self {
            grant_id,
            node_ed25519: node_ed,
            issued_at,
            signature: node.sign(&scope),
        }
    }

    /// Verify the node's signature and decode an acknowledgement.
    pub fn verify_and_decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        let mut r = Reader::new(bytes);
        let version = r.u8()?;
        if version != PROVISION_VERSION {
            return Err(CryptoError::UnsupportedVersion(version));
        }
        let grant_id = r.array16()?;
        let node_ed25519 = r.array32()?;
        let issued_at = r.u64()?;
        let signature = r.array64()?;
        r.finish()?;

        let mut body = Vec::with_capacity(57);
        body.push(version);
        body.extend_from_slice(&grant_id);
        body.extend_from_slice(&node_ed25519);
        body.extend_from_slice(&issued_at.to_be_bytes());

        let mut scope = Vec::with_capacity(ACK_CONTEXT.len() + body.len());
        scope.extend_from_slice(ACK_CONTEXT);
        scope.extend_from_slice(&body);

        if !verify(&PeerId(node_ed25519), &scope, &signature) {
            return Err(CryptoError::BadSignature);
        }

        Ok(Self {
            grant_id,
            node_ed25519,
            issued_at,
            signature,
        })
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(121);
        out.push(PROVISION_VERSION);
        out.extend_from_slice(&self.grant_id);
        out.extend_from_slice(&self.node_ed25519);
        out.extend_from_slice(&self.issued_at.to_be_bytes());
        out.extend_from_slice(&self.signature);
        out
    }
}

/// This device's own membership in a mesh network.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Enrollment {
    pub network_id: [u8; 16],
    pub role_flags: u32,
    pub ttl_secs: u32,
    pub storage_bytes: u32,
    /// Ed25519 public key of the authority that enrolled this device.
    pub granted_by: [u8; 32],
    pub grant_id: [u8; 16],
    pub issued_at: u64,
    pub expires_at: u64,
    pub enrolled_at: u64,
}

/// A peer this device successfully enrolled into the network.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProvisionedPeer {
    pub peer_id: [u8; 32],
    pub network_id: [u8; 16],
    pub role_flags: u32,
    pub ttl_secs: u32,
    pub storage_bytes: u32,
    pub grant_id: [u8; 16],
    pub granted_by: [u8; 32],
    pub issued_at: u64,
    pub expires_at: u64,
}

/// Seal a grant to the node it is issued to.
///
/// The returned packet ID must be used as the outer frame's packet ID, because
/// the sealed envelope authenticates it as associated data. Only the node
/// holding the matching X25519 secret can open the result.
pub fn seal_grant(
    provisioner: &Identity,
    node: &PublicIdentity,
    grant: &ProvisionGrant,
    now_ms: u64,
) -> Result<(PacketId, Vec<u8>), CryptoError> {
    let packet_id = PacketId::derive(
        b"mesh/provision/seal",
        &[&grant.grant_id, &node.ed25519],
    );
    let dest_hint = node.dest_hint();
    let body = grant.encode();
    let envelope = seal(
        provisioner,
        node,
        packet_id,
        dest_hint,
        PacketType::Provisioning,
        CONTENT_PROVISION,
        &body,
        now_ms,
    )?;
    Ok((packet_id, envelope.encode()))
}

/// Open a sealed grant and check it is addressed to us.
///
/// Also enforces that the authority named inside the grant is the same peer
/// that sealed it, so a relay cannot re-point a grant at a different issuer.
pub fn open_grant(
    node: &Identity,
    packet_id: PacketId,
    dest_hint: DestHint,
    sealed: &[u8],
) -> Result<ProvisionGrant, ProvisionError> {
    let envelope = SealedEnvelope::decode(sealed)?;
    let opened = open_sealed(
        node,
        packet_id,
        dest_hint,
        PacketType::Provisioning,
        &envelope,
    )?;
    if opened.content_type != CONTENT_PROVISION {
        return Err(ProvisionError::Crypto(CryptoError::Malformed));
    }
    let grant = ProvisionGrant::verify_and_decode(&opened.body)?;
    if opened.sender.ed25519 != grant.granted_by {
        return Err(ProvisionError::AuthorityMismatch);
    }
    Ok(grant)
}

/// Derive the network identifier for a given authority.
///
/// A network is named after the peer that enrols its nodes, so a second
/// phone running Lattice forms its own network rather than silently joining
/// somebody else's. Group membership is a separate problem and is not
/// modelled here.
pub fn network_id_for(authority_ed: &[u8; 32]) -> [u8; 16] {
    let mut material = Vec::with_capacity(NETWORK_CONTEXT.len() + 32);
    material.extend_from_slice(NETWORK_CONTEXT);
    material.extend_from_slice(authority_ed);
    let digest = blake3::hash(&material);
    let mut out = [0u8; 16];
    out.copy_from_slice(&digest.as_bytes()[..16]);
    out
}

/// Derive the stable factory tag of a device from its identity key.
///
/// The tag survives reboots (it is a pure function of the identity) and
/// changes when the identity is rotated, so it can be used to tell a
/// re-provisioned device apart from the previous one.
pub fn factory_tag_for(identity_ed: &[u8; 32]) -> [u8; 8] {
    let mut material = Vec::with_capacity(FACTORY_TAG_CONTEXT.len() + 32);
    material.extend_from_slice(FACTORY_TAG_CONTEXT);
    material.extend_from_slice(identity_ed);
    let digest = blake3::hash(&material);
    let mut out = [0u8; 8];
    out.copy_from_slice(&digest.as_bytes()[..8]);
    out
}

// ── wire helpers ──

struct Reader<'a> {
    bytes: &'a [u8],
    offset: usize,
}

impl<'a> Reader<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self { bytes, offset: 0 }
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], CryptoError> {
        if self.offset + n > self.bytes.len() {
            return Err(CryptoError::Malformed);
        }
        let out = &self.bytes[self.offset..self.offset + n];
        self.offset += n;
        Ok(out)
    }

    fn u8(&mut self) -> Result<u8, CryptoError> {
        Ok(self.take(1)?[0])
    }

    fn u32(&mut self) -> Result<u32, CryptoError> {
        let b = self.take(4)?;
        Ok(u32::from_be_bytes(b.try_into().expect("4-byte slice")))
    }

    fn u64(&mut self) -> Result<u64, CryptoError> {
        let b = self.take(8)?;
        Ok(u64::from_be_bytes(b.try_into().expect("8-byte slice")))
    }

    fn array8(&mut self) -> Result<[u8; 8], CryptoError> {
        Ok(self.take(8)?.try_into().expect("8-byte slice"))
    }

    fn array16(&mut self) -> Result<[u8; 16], CryptoError> {
        Ok(self.take(16)?.try_into().expect("16-byte slice"))
    }

    fn array32(&mut self) -> Result<[u8; 32], CryptoError> {
        Ok(self.take(32)?.try_into().expect("32-byte slice"))
    }

    fn array64(&mut self) -> Result<[u8; 64], CryptoError> {
        Ok(self.take(64)?.try_into().expect("64-byte slice"))
    }

    fn finish(&self) -> Result<(), CryptoError> {
        if self.offset != self.bytes.len() {
            return Err(CryptoError::Malformed);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::identity::Identity;

    fn node(seed: u8) -> Identity {
        Identity::from_seeds([seed; 32], [seed.wrapping_add(1); 32])
    }

    fn grant_for(provisioner: &Identity, node_id: &Identity) -> ProvisionGrant {
        ProvisionGrant::issue(
            provisioner,
            node_id.public().ed25519,
            node_id.public().x25519,
            network_id_for(&provisioner.public().ed25519),
            role::RELAY | role::STORE,
            7,
            1_048_576,
            1_000,
            2_000,
        )
    }

    #[test]
    fn invite_roundtrip() {
        let alice = node(1);
        let invite = ProvisionInvite::sign(&alice, [7u8; 8], "Relay-Board-v2");
        let decoded = ProvisionInvite::verify_and_decode(&invite.encode()).unwrap();
        assert_eq!(decoded, invite);
        assert_eq!(decoded.model, "Relay-Board-v2");
        assert_eq!(decoded.ed25519, alice.public().ed25519);
        assert_eq!(decoded.dest_hint(), alice.dest_hint());
    }

    #[test]
    fn invite_rejects_tampered_key() {
        let alice = node(1);
        let mut encoded = ProvisionInvite::sign(&alice, [7u8; 8], "Board").encode();
        encoded[1] ^= 0xff; // first byte of the ed25519 key
        assert_eq!(
            ProvisionInvite::verify_and_decode(&encoded),
            Err(CryptoError::BadSignature)
        );
    }

    #[test]
    fn invite_rejects_tampered_model() {
        let alice = node(1);
        let mut encoded = ProvisionInvite::sign(&alice, [7u8; 8], "Board").encode();
        let len = encoded.len();
        encoded[len - 65] ^= 0xff; // first model byte
        assert_eq!(
            ProvisionInvite::verify_and_decode(&encoded),
            Err(CryptoError::BadSignature)
        );
    }

    #[test]
    fn invite_rejects_truncated() {
        let alice = node(1);
        let encoded = ProvisionInvite::sign(&alice, [7u8; 8], "Board").encode();
        assert_eq!(
            ProvisionInvite::verify_and_decode(&encoded[..encoded.len() - 1]),
            Err(CryptoError::Malformed)
        );
    }

    #[test]
    fn invite_model_is_length_capped() {
        let alice = node(1);
        let long = "x".repeat(200);
        let invite = ProvisionInvite::sign(&alice, [1u8; 8], &long);
        assert_eq!(invite.model.len(), MAX_MODEL_LEN);
        let decoded = ProvisionInvite::verify_and_decode(&invite.encode()).unwrap();
        assert_eq!(decoded.model.len(), MAX_MODEL_LEN);
    }

    #[test]
    fn grant_roundtrip() {
        let provisioner = node(2);
        let target = node(3);
        let grant = grant_for(&provisioner, &target);
        let decoded = ProvisionGrant::verify_and_decode(&grant.encode()).unwrap();
        assert_eq!(decoded, grant);
        assert_eq!(decoded.granted_by, provisioner.public().ed25519);
        assert!(decoded.is_for(
            &target.public().ed25519,
            &target.public().x25519
        ));
    }

    #[test]
    fn grant_rejects_another_provisioner() {
        let provisioner = node(2);
        let impostor = node(9);
        let target = node(3);
        let grant = grant_for(&provisioner, &target);

        // Re-sign the same body with a different key but keep the old
        // `granted_by`, which is what a relay rewriting the issuer would do.
        let mut body = grant.encode();
        body.truncate(body.len() - 64);
        let mut scope = Vec::new();
        scope.extend_from_slice(GRANT_CONTEXT);
        scope.extend_from_slice(&body);
        let mut forged = body.clone();
        forged.extend_from_slice(&impostor.sign(&scope));

        assert_eq!(
            ProvisionGrant::verify_and_decode(&forged),
            Err(CryptoError::BadSignature)
        );
    }

    #[test]
    fn grant_rejects_tampered_budget() {
        let provisioner = node(2);
        let target = node(3);
        let grant = grant_for(&provisioner, &target);
        let mut encoded = grant.encode();
        // storage_bytes sits at offset 105 (version + ids + keys + flags).
        encoded[105] ^= 0x01;
        assert_eq!(
            ProvisionGrant::verify_and_decode(&encoded),
            Err(CryptoError::BadSignature)
        );
    }

    #[test]
    fn grant_rejects_tampered_network() {
        let provisioner = node(2);
        let target = node(3);
        let grant = grant_for(&provisioner, &target);
        let mut encoded = grant.encode();
        encoded[17] ^= 0xff; // first byte of network_id
        assert_eq!(
            ProvisionGrant::verify_and_decode(&encoded),
            Err(CryptoError::BadSignature)
        );
    }

    #[test]
    fn grant_rejects_wrong_node() {
        let provisioner = node(2);
        let target = node(3);
        let other = node(4);
        let grant = grant_for(&provisioner, &target);
        assert!(!grant.is_for(&other.public().ed25519, &other.public().x25519));
    }

    #[test]
    fn grant_expiry() {
        let provisioner = node(2);
        let target = node(3);
        let grant = grant_for(&provisioner, &target);
        assert!(!grant.is_expired(1_999));
        assert!(grant.is_expired(2_001));
    }

    #[test]
    fn grant_id_is_deterministic() {
        let provisioner = node(2);
        let target = node(3);
        let a = grant_for(&provisioner, &target);
        let b = grant_for(&provisioner, &target);
        assert_eq!(a.grant_id, b.grant_id);

        let other_target = node(5);
        let c = grant_for(&provisioner, &other_target);
        assert_ne!(a.grant_id, c.grant_id);
    }

    #[test]
    fn sealed_grant_roundtrip() {
        let provisioner = node(2);
        let target = node(3);
        let grant = grant_for(&provisioner, &target);
        let node_pub = target.public();
        let (packet_id, sealed) =
            seal_grant(&provisioner, &node_pub, &grant, 1_500).unwrap();
        let opened = open_grant(
            &target,
            packet_id,
            node_pub.dest_hint(),
            &sealed,
        )
        .unwrap();
        assert_eq!(opened, grant);
    }

    #[test]
    fn sealed_grant_rejects_other_node() {
        let provisioner = node(2);
        let target = node(3);
        let stranger = node(4);
        let grant = grant_for(&provisioner, &target);
        let (packet_id, sealed) =
            seal_grant(&provisioner, &target.public(), &grant, 1_500).unwrap();
        let err = open_grant(&stranger, packet_id, stranger.dest_hint(), &sealed)
            .unwrap_err();
        assert!(matches!(err, ProvisionError::Crypto(_)));
    }

    #[test]
    fn sealed_grant_is_bound_to_the_packet_id() {
        let provisioner = node(2);
        let target = node(3);
        let grant = grant_for(&provisioner, &target);
        let (_packet_id, sealed) =
            seal_grant(&provisioner, &target.public(), &grant, 1_500).unwrap();
        let other_id = PacketId::new_v7(999);
        let err = open_grant(&target, other_id, target.dest_hint(), &sealed).unwrap_err();
        assert!(matches!(err, ProvisionError::Crypto(_)));
    }

    #[test]
    fn ack_roundtrip() {
        let target = node(3);
        let grant_id = [42u8; 16];
        let ack = ProvisionAck::sign(&target, grant_id, 1_234);
        let decoded = ProvisionAck::verify_and_decode(&ack.encode()).unwrap();
        assert_eq!(decoded, ack);
        assert_eq!(decoded.grant_id, grant_id);
        assert_eq!(decoded.node_ed25519, target.public().ed25519);
    }

    #[test]
    fn ack_rejects_tampered_grant_id() {
        let target = node(3);
        let ack = ProvisionAck::sign(&target, [42u8; 16], 1_234);
        let mut encoded = ack.encode();
        encoded[1] ^= 0xff;
        assert_eq!(
            ProvisionAck::verify_and_decode(&encoded),
            Err(CryptoError::BadSignature)
        );
    }

    #[test]
    fn network_id_is_stable_and_authority_specific() {
        let a = node(2);
        let b = node(3);
        let id_a = network_id_for(&a.public().ed25519);
        assert_eq!(id_a, network_id_for(&a.public().ed25519));
        assert_ne!(id_a, network_id_for(&b.public().ed25519));
    }

    #[test]
    fn factory_tag_is_stable_and_identity_specific() {
        let a = node(2);
        let b = node(3);
        assert_eq!(
            factory_tag_for(&a.public().ed25519),
            factory_tag_for(&a.public().ed25519)
        );
        assert_ne!(
            factory_tag_for(&a.public().ed25519),
            factory_tag_for(&b.public().ed25519)
        );
    }
}
