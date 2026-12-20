use std::collections::{HashMap, HashSet, VecDeque};

use thiserror::Error;

use mesh_crypto::custody::CustodyReceipt;
use mesh_crypto::identity::{CryptoError, Identity, PublicIdentity};
use mesh_crypto::sealed::{
    open as open_sealed, seal, OpenedMessage, SealedEnvelope, CONTENT_RECEIPT, CONTENT_TEXT,
};
use mesh_protocol::bloom::LayeredBloom;
use mesh_protocol::bundle::{BundlePriority, BundleStatus};
use mesh_protocol::fragment::Reassembler;
use mesh_protocol::ids::{DestHint, PacketId, PeerId};
use mesh_protocol::packet::{Flags, Frame, PacketType, ProtocolError};
use mesh_protocol::sync::SyncSummary;
use mesh_store::model::{
    BundleStore, MessageRecord, NeighborRecord, StoreError, StoreOp, StoredBundle,
    TransmissionAction, TransmissionEntry,
};

use crate::limiter::LinkLimiter;
use crate::priority::effective_priority;
use crate::strategy::{self, RoutingStrategy, StrategyKind};

/// One Bloom false positive per peer can withhold a bundle from that peer
/// forever, because layers are never dropped. Every epoch the router spends one
/// frame re-sending a Bloom-blocked bundle so the error cannot be permanent.
const PROBE_EPOCH_SECS: u64 = 300;
/// Probe at most once every N contacts with a given peer.
const PROBE_EVERY_CONTACTS: u32 = 16;

#[derive(Clone, Debug)]
pub struct RouterConfig {
    /// Absolute age after which a bundle is discarded, regardless of hops.
    pub max_bundle_age_secs: u64,
    /// Relay queue byte cap. Eviction drops low-priority, oldest bundles first.
    pub max_store_bytes: usize,
    pub default_ttl: u8,
    pub max_frames_per_sync: usize,
    /// Per-link bundle budget. The only rate limit a sealed-sender relay can
    /// enforce, since it never sees the source identity.
    pub frames_per_minute: u32,
    /// Storage quota for one destination. Protects a single hot recipient from
    /// consuming the whole relay cache.
    pub max_bytes_per_dest: usize,
    /// Forwarding strategy. See [`crate::strategy`].
    pub strategy: StrategyKind,
    /// Maximum number of packet IDs held in the bounded temporary relay seen
    /// cache. Relays cannot authenticate sealed payloads, so their duplicate
    /// suppression is deliberately temporary and never persisted.
    pub relay_seen_limit: usize,
    /// Seconds a relay packet ID remains in the temporary seen cache.
    pub relay_seen_ttl_secs: u64,
}

impl Default for RouterConfig {
    fn default() -> Self {
        Self {
            max_bundle_age_secs: 24 * 60 * 60,
            max_store_bytes: 100 * 1024 * 1024,
            default_ttl: mesh_protocol::MAX_HOP,
            max_frames_per_sync: 64,
            frames_per_minute: 240,
            max_bytes_per_dest: 5 * 1024 * 1024,
            strategy: StrategyKind::Epidemic,
            relay_seen_limit: 4_096,
            relay_seen_ttl_secs: 60 * 60,
        }
    }
}

#[derive(Clone, Debug, Default)]
pub struct RouterStats {
    pub frames_in: u64,
    pub frames_out: u64,
    pub bytes_in: u64,
    pub bytes_out: u64,
    pub duplicates: u64,
    pub delivered: u64,
    pub stored: u64,
    pub dropped: u64,
    pub expired: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum DropReason {
    BadFrame,
    Expired,
    TtlExhausted,
}

#[derive(Debug)]
pub enum IngestOutcome {
    Delivered {
        packet_id: PacketId,
        message: OpenedMessage,
    },
    Stored {
        packet_id: PacketId,
    },
    Duplicate {
        packet_id: PacketId,
    },
    Dropped {
        packet_id: PacketId,
        reason: DropReason,
    },
    /// A relay announced it has taken custody of a bundle.
    Custody {
        packet_id: PacketId,
        custodian: [u8; 32],
    },
    /// The frame could not be durably committed. Callers must not report it as
    /// delivered, stored, or surfaced to the UI until a successful retry.
    StorageFailure {
        packet_id: PacketId,
    },
}

pub struct Router {
    pub identity: Identity,
    pub store: Box<dyn BundleStore>,
    pub reassembler: Reassembler,
    pub config: RouterConfig,
    pub stats: RouterStats,
    /// One bucket per peer link. A sealed-sender relay cannot rate-limit by
    /// source identity, so airtime fairness is enforced per connection.
    limiters: HashMap<DestHint, LinkLimiter>,
    /// Contact counter per peer, used to throttle Bloom probes.
    probes: HashMap<DestHint, u32>,
    /// Pluggable forwarding policy.
    pub strategy: Box<dyn RoutingStrategy>,
    /// Remaining spray copies per bundle for bounded strategies.
    spray: HashMap<PacketId, u32>,
    /// Bounded, in-memory seen cache for frames a relay accepted. Never written
    /// to the persistent `seen_packets` table because relays cannot verify the
    /// sealed payload, so committing an attacker-chosen ID for the lifetime of
    /// the database would poison dedup and grow without bound.
    relay_seen: HashMap<PacketId, u64>,
    relay_seen_order: VecDeque<PacketId>,
}

impl Router {
    pub fn new(identity: Identity, store: Box<dyn BundleStore>, config: RouterConfig) -> Self {
        let strategy = strategy::for_kind(config.strategy);
        Self {
            identity,
            store,
            reassembler: Reassembler::new(4 * 1024 * 1024),
            config,
            stats: RouterStats::default(),
            limiters: HashMap::new(),
            probes: HashMap::new(),
            strategy,
            spray: HashMap::new(),
            relay_seen: HashMap::new(),
            relay_seen_order: VecDeque::new(),
        }
    }

    /// True when `id` is in the bounded temporary relay seen cache.
    fn relay_seen_contains(&self, id: &PacketId, now: u64) -> bool {
        self.relay_seen
            .get(id)
            .is_some_and(|seen_at| now.saturating_sub(*seen_at) <= self.config.relay_seen_ttl_secs)
    }

    /// Remember a packet ID a relay accepted. The cache is capped by entry
    /// count and evicts the oldest entry first; maintenance also expires old
    /// entries by age.
    fn note_relay_seen(&mut self, id: PacketId, now: u64) {
        if self.config.relay_seen_limit == 0 {
            return;
        }
        if let Some(seen_at) = self.relay_seen.get_mut(&id) {
            *seen_at = now;
            return;
        }
        while self.relay_seen.len() >= self.config.relay_seen_limit {
            let Some(oldest) = self.relay_seen_order.pop_front() else {
                break;
            };
            self.relay_seen.remove(&oldest);
        }
        self.relay_seen.insert(id, now);
        self.relay_seen_order.push_back(id);
    }

    fn prune_relay_seen(&mut self, cutoff: u64) -> usize {
        let before = self.relay_seen.len();
        self.relay_seen.retain(|_, seen_at| *seen_at >= cutoff);
        if self.relay_seen.len() != before {
            self.relay_seen_order
                .retain(|id| self.relay_seen.contains_key(id));
        }
        before - self.relay_seen.len()
    }

    /// Swap the forwarding policy at runtime. Clears bounded-copy state so the
    /// new strategy starts from a clean slate.
    pub fn set_strategy(&mut self, kind: StrategyKind) {
        self.config.strategy = kind;
        self.strategy = strategy::for_kind(kind);
        self.spray.clear();
    }

    /// Record a radio encounter and update the peer's delivery predictability.
    pub fn note_encounter(&mut self, peer_id: &[u8; 32], rssi: i32, now: u64) -> f32 {
        let hint = DestHint::of(&PeerId(*peer_id));
        self.store
            .record_encounter(peer_id, &hint.0, rssi, now)
            .unwrap_or(0.0)
    }

    pub fn neighbors(&self) -> Vec<NeighborRecord> {
        self.store.neighbors()
    }

    /// Formally accept custody of a stored bundle and broadcast a signed
    /// receipt. Returns `Ok(false)` if the bundle is not in our queue, and a
    /// storage error if the custody transition, receipt bundle, or
    /// accountability record could not be committed atomically.
    pub fn accept_custody(&mut self, packet_id: PacketId, now: u64) -> Result<bool, StoreError> {
        if self.store.get(&packet_id).is_none() {
            return Ok(false);
        }
        let origin = self.identity.dest_hint();
        let mut ops = vec![
            StoreOp::SetCustody {
                packet_id,
                custody: true,
            },
            StoreOp::SetStatus {
                packet_id,
                status: BundleStatus::InTransit.code(),
            },
            StoreOp::LogTransmission(self.tx_entry(
                packet_id,
                DestHint::broadcast(),
                TransmissionAction::CustodyAccepted,
                now,
            )),
        ];

        let receipt = CustodyReceipt::sign(&self.identity, packet_id, now);
        let custody_id = PacketId::derive(b"mesh/custody", &[packet_id.as_bytes(), &origin.0]);
        if let Ok(frame) = Frame::new(
            PacketType::Custody,
            Flags::default(),
            self.config.default_ttl,
            DestHint::broadcast(),
            custody_id,
            now,
            receipt.encode(),
        ) {
            let bundle = self.bundle_from_frame(&frame, BundlePriority::Expedited.code(), origin);
            ops.push(StoreOp::StoreBundle(bundle));
            ops.push(StoreOp::MarkSeen {
                packet_id: custody_id,
                now,
            });
        }
        // A conflict here is the deterministic custody receipt already having
        // been queued by an earlier successful acceptance: idempotent success.
        self.store.apply_atomic(&ops)?;
        Ok(true)
    }

    pub fn custody_of(&self, packet_id: &PacketId) -> bool {
        self.store
            .get(packet_id)
            .map(|bundle| bundle.custody)
            .unwrap_or(false)
    }

    fn admit(
        &mut self,
        bundle: &StoredBundle,
        peer_hint: DestHint,
        neighbors: &[NeighborRecord],
    ) -> bool {
        let Some(decision) = self.strategy.decide(bundle, peer_hint, neighbors) else {
            return false;
        };
        if decision.direct {
            return true;
        }
        match decision.copies_left {
            None => true,
            Some(budget) => {
                let left = self
                    .spray
                    .entry(bundle.packet_id)
                    .or_insert_with(|| budget.max(1));
                *left > 0
            }
        }
    }

    fn note_emitted(&mut self, bundle: &StoredBundle, peer_hint: DestHint) {
        if bundle.dest_hint == peer_hint {
            return;
        }
        if let Some(left) = self.spray.get_mut(&bundle.packet_id) {
            *left = left.saturating_sub(1);
        }
    }

    /// Seal a 1:1 message into a frame. The caller decides whether to persist
    /// it (via `store_frame`) before offering it to peers.
    pub fn compose_direct(
        &self,
        recipient: &PublicIdentity,
        body: &[u8],
        now: u64,
        ttl: u8,
        requires_ack: bool,
    ) -> Result<Frame, RouterError> {
        let packet_id = PacketId::new_v7(now.saturating_mul(1_000));
        self.compose_direct_with_id(recipient, body, packet_id, now, ttl, requires_ack)
    }

    /// Same as [`compose_direct`](Self::compose_direct) but with a caller-chosen
    /// packet ID. The simulator uses this to stay reproducible across runs.
    pub fn compose_direct_with_id(
        &self,
        recipient: &PublicIdentity,
        body: &[u8],
        packet_id: PacketId,
        now: u64,
        ttl: u8,
        requires_ack: bool,
    ) -> Result<Frame, RouterError> {
        let dest_hint = recipient.dest_hint();
        let flags = if requires_ack {
            Flags::default().with(Flags::REQUIRES_ACK)
        } else {
            Flags::default()
        };
        let envelope = seal(
            &self.identity,
            recipient,
            packet_id,
            dest_hint,
            PacketType::Direct,
            CONTENT_TEXT,
            body,
            now,
        )?;
        Ok(Frame::new(
            PacketType::Direct,
            flags,
            ttl,
            dest_hint,
            packet_id,
            now,
            envelope.encode(),
        )?)
    }

    /// Persist a frame for store-and-forward. Returns `Ok(false)` if it was
    /// already present. The source hint is unknown for relayed frames because
    /// the sender identity is sealed.
    pub fn store_frame(
        &mut self,
        frame: &Frame,
        now: u64,
        priority: u8,
    ) -> Result<bool, StoreError> {
        self.store_frame_from(frame, now, priority, DestHint::broadcast())
    }

    /// Persist a frame we composed ourselves, recording our own hint as the
    /// origin so the UI can attribute the bundle.
    pub fn store_local_frame(
        &mut self,
        frame: &Frame,
        now: u64,
        priority: u8,
    ) -> Result<bool, StoreError> {
        let origin = self.identity.dest_hint();
        self.store_frame_from(frame, now, priority, origin)
    }

    /// Persist a locally composed direct message and its plaintext history row
    /// atomically. The bundle insert, seen-ID commit and message insert share
    /// one store transaction, so a failure cannot surface a sent message in the
    /// thread without a queued copy (or vice versa).
    pub fn store_local_message(
        &mut self,
        frame: &Frame,
        now: u64,
        priority: u8,
        record: MessageRecord,
    ) -> Result<bool, StoreError> {
        let packet_id = frame.header.packet_id;
        if self.store.contains(&packet_id) {
            return Ok(false);
        }
        self.make_room_for_dest(frame);
        let origin = self.identity.dest_hint();
        let bundle = self.bundle_from_frame(frame, priority, origin);
        let ops = [
            StoreOp::InsertBundle(bundle),
            StoreOp::MarkSeen { packet_id, now },
            StoreOp::InsertMessage(record),
        ];
        if self.store.apply_atomic(&ops)? {
            self.stats.stored += 1;
            Ok(true)
        } else {
            Ok(false)
        }
    }

    /// Persist a frame we originated ourselves (or that a caller has already
    /// authenticated). Commits the packet ID to the durable seen set, bundle
    /// insert and seen commit atomically, so sync summaries advertise it.
    pub fn store_frame_from(
        &mut self,
        frame: &Frame,
        now: u64,
        priority: u8,
        source_hint: DestHint,
    ) -> Result<bool, StoreError> {
        let packet_id = frame.header.packet_id;
        if self.store.contains(&packet_id) {
            return Ok(false);
        }
        self.make_room_for_dest(frame);
        let bundle = self.bundle_from_frame(frame, priority, source_hint);
        let ops = [
            StoreOp::InsertBundle(bundle),
            StoreOp::MarkSeen { packet_id, now },
        ];
        if self.store.apply_atomic(&ops)? {
            self.stats.stored += 1;
            Ok(true)
        } else {
            Ok(false)
        }
    }

    /// Materialise the stored-bundle row for one frame, including the absolute
    /// expiry every node agrees on instead of restarting the clock per relay.
    fn bundle_from_frame(
        &self,
        frame: &Frame,
        priority: u8,
        source_hint: DestHint,
    ) -> StoredBundle {
        StoredBundle {
            packet_id: frame.header.packet_id,
            dest_hint: frame.header.dest_hint,
            source_hint,
            packet_type: frame.header.packet_type.as_u8(),
            ttl: frame.header.ttl,
            max_hops: frame.header.ttl.saturating_add(frame.header.hop_count),
            hop_count: frame.header.hop_count,
            priority,
            status: BundleStatus::Pending.code(),
            custody: false,
            raw_frame: frame.encode(),
            expires_at: frame
                .header
                .created_at
                .saturating_add(self.config.max_bundle_age_secs),
            created_at: frame.header.created_at,
        }
    }

    /// Per-destination quota: evict the least valuable bundles already queued
    /// for this recipient before admitting a new one.
    fn make_room_for_dest(&mut self, frame: &Frame) {
        let frame_bytes = frame.size();
        let dest = frame.header.dest_hint;
        if frame_bytes <= self.config.max_bytes_per_dest
            && self.store.bytes_for_dest(&dest) + frame_bytes > self.config.max_bytes_per_dest
        {
            let mut guard = 0;
            while self.store.bytes_for_dest(&dest) + frame_bytes > self.config.max_bytes_per_dest
                && guard < 64
            {
                if self.store.evict_dest_lowest(&dest, 8) == 0 {
                    break;
                }
                guard += 1;
            }
        }
    }

    /// Process one complete outer frame with an unknown previous hop.
    pub fn ingest(&mut self, bytes: &[u8], now: u64) -> IngestOutcome {
        self.ingest_from(bytes, now, DestHint::broadcast())
    }

    /// Process one complete outer frame received from `peer_hint`.
    pub fn ingest_from(&mut self, bytes: &[u8], now: u64, peer_hint: DestHint) -> IngestOutcome {
        let frame = match Frame::decode(bytes) {
            Ok(frame) => frame,
            Err(_) => {
                self.stats.dropped += 1;
                return IngestOutcome::Dropped {
                    packet_id: PacketId::default(),
                    reason: DropReason::BadFrame,
                };
            }
        };

        let packet_id = frame.header.packet_id;
        self.stats.frames_in += 1;
        self.stats.bytes_in += bytes.len() as u64;

        // Expiry is checked before any seen bookkeeping: an expired frame must
        // never poison duplicate suppression for a later valid frame.
        if frame.is_expired(now, self.config.max_bundle_age_secs) {
            self.stats.dropped += 1;
            if self
                .log_tx(packet_id, peer_hint, TransmissionAction::Dropped, now)
                .is_err()
            {
                return IngestOutcome::StorageFailure { packet_id };
            }
            return IngestOutcome::Dropped {
                packet_id,
                reason: DropReason::Expired,
            };
        }

        if frame.header.packet_type == PacketType::Custody {
            let receipt = match CustodyReceipt::decode(&frame.payload) {
                Ok(receipt) if receipt.verify() => receipt,
                _ => {
                    self.stats.dropped += 1;
                    if self
                        .log_tx(packet_id, peer_hint, TransmissionAction::Dropped, now)
                        .is_err()
                    {
                        return IngestOutcome::StorageFailure { packet_id };
                    }
                    return IngestOutcome::Dropped {
                        packet_id,
                        reason: DropReason::BadFrame,
                    };
                }
            };
            let ops = [
                StoreOp::MarkSeen { packet_id, now },
                StoreOp::SetCustody {
                    packet_id: receipt.packet_id,
                    custody: true,
                },
                StoreOp::SetStatus {
                    packet_id: receipt.packet_id,
                    status: BundleStatus::InTransit.code(),
                },
                StoreOp::LogTransmission(self.tx_entry(
                    receipt.packet_id,
                    peer_hint,
                    TransmissionAction::CustodyAccepted,
                    now,
                )),
            ];
            return match self.store.apply_atomic(&ops) {
                Ok(true) => IngestOutcome::Custody {
                    packet_id: receipt.packet_id,
                    custodian: receipt.custodian.ed25519,
                },
                Ok(false) => {
                    self.stats.duplicates += 1;
                    IngestOutcome::Duplicate { packet_id }
                }
                Err(_) => IngestOutcome::StorageFailure { packet_id },
            };
        }

        if frame.header.dest_hint == self.identity.dest_hint() {
            let envelope = match SealedEnvelope::decode(&frame.payload) {
                Ok(envelope) => envelope,
                Err(_) => {
                    self.stats.dropped += 1;
                    if self
                        .log_tx(packet_id, peer_hint, TransmissionAction::Dropped, now)
                        .is_err()
                    {
                        return IngestOutcome::StorageFailure { packet_id };
                    }
                    return IngestOutcome::Dropped {
                        packet_id,
                        reason: DropReason::BadFrame,
                    };
                }
            };
            return match open_sealed(
                &self.identity,
                packet_id,
                frame.header.dest_hint,
                frame.header.packet_type,
                &envelope,
            ) {
                Ok(message) => {
                    // A destination commits a seen ID only after the sealed
                    // envelope has authenticated. Malformed, forged or expired
                    // frames with the same ID never suppress this valid one.
                    // The seen ID, bundle status, accountability record,
                    // plaintext history row (or receipt confirmation) and any
                    // outbound receipt share one transaction: a crash or
                    // storage error can neither lose the message while
                    // acknowledging it nor hide it from the UI after a
                    // partial commit.
                    let mut ops = vec![
                        StoreOp::MarkSeen { packet_id, now },
                        StoreOp::SetStatus {
                            packet_id,
                            status: BundleStatus::Delivered.code(),
                        },
                        StoreOp::LogTransmission(self.tx_entry(
                            packet_id,
                            peer_hint,
                            TransmissionAction::Received,
                            now,
                        )),
                    ];
                    if message.content_type == CONTENT_TEXT {
                        let our_ed = self.identity.public().ed25519;
                        ops.push(StoreOp::InsertMessage(MessageRecord {
                            msg_id: packet_id.0,
                            conv_id: conversation_id(&our_ed, &message.sender.ed25519),
                            sender_id: message.sender.ed25519,
                            peer_id: message.sender.ed25519,
                            body: String::from_utf8_lossy(&message.body).into_owned(),
                            created_at: now,
                        }));
                    } else if message.content_type == CONTENT_RECEIPT && message.body.len() == 16 {
                        let mut ack = [0u8; 16];
                        ack.copy_from_slice(&message.body[..16]);
                        ops.push(StoreOp::ConfirmMessage(ack));
                    }
                    if frame.header.flags.contains(Flags::REQUIRES_ACK)
                        && message.content_type != CONTENT_RECEIPT
                    {
                        if let Some(receipt_frame) =
                            self.receipt_frame(&message.sender, packet_id, now)
                        {
                            let receipt_id = receipt_frame.header.packet_id;
                            let origin = self.identity.dest_hint();
                            ops.push(StoreOp::StoreBundle(self.bundle_from_frame(
                                &receipt_frame,
                                100,
                                origin,
                            )));
                            ops.push(StoreOp::MarkSeen {
                                packet_id: receipt_id,
                                now,
                            });
                        }
                    }
                    match self.store.apply_atomic(&ops) {
                        Ok(true) => {
                            self.stats.delivered += 1;
                            IngestOutcome::Delivered { packet_id, message }
                        }
                        Ok(false) => {
                            self.stats.duplicates += 1;
                            IngestOutcome::Duplicate { packet_id }
                        }
                        Err(_) => IngestOutcome::StorageFailure { packet_id },
                    }
                }
                Err(_) => {
                    self.stats.dropped += 1;
                    if self
                        .log_tx(packet_id, peer_hint, TransmissionAction::Dropped, now)
                        .is_err()
                    {
                        return IngestOutcome::StorageFailure { packet_id };
                    }
                    IngestOutcome::Dropped {
                        packet_id,
                        reason: DropReason::BadFrame,
                    }
                }
            };
        }

        // Relay path. Relays cannot verify the sealed payload, so duplicate
        // suppression uses the bounded in-memory cache and the queued bundle
        // table only; nothing here writes to the durable destination seen set.
        if self.store.contains(&packet_id) || self.relay_seen_contains(&packet_id, now) {
            self.stats.duplicates += 1;
            return IngestOutcome::Duplicate { packet_id };
        }

        let Some(forwarded) = frame.forward() else {
            self.stats.dropped += 1;
            if self
                .log_tx(packet_id, peer_hint, TransmissionAction::Dropped, now)
                .is_err()
            {
                return IngestOutcome::StorageFailure { packet_id };
            }
            return IngestOutcome::Dropped {
                packet_id,
                reason: DropReason::TtlExhausted,
            };
        };

        let priority = BundlePriority::from_flags(forwarded.header.flags).code();
        self.make_room_for_dest(&forwarded);
        let bundle = self.bundle_from_frame(&forwarded, priority, peer_hint);
        let ops = [
            StoreOp::InsertBundle(bundle),
            StoreOp::LogTransmission(self.tx_entry(
                packet_id,
                peer_hint,
                TransmissionAction::Received,
                now,
            )),
        ];
        match self.store.apply_atomic(&ops) {
            Ok(true) => {
                self.note_relay_seen(packet_id, now);
                self.stats.stored += 1;
                IngestOutcome::Stored { packet_id }
            }
            Ok(false) => {
                self.stats.duplicates += 1;
                IngestOutcome::Duplicate { packet_id }
            }
            Err(_) => IngestOutcome::StorageFailure { packet_id },
        }
    }

    /// Build the signed accountability record for one handling event.
    fn tx_entry(
        &self,
        packet_id: PacketId,
        peer_hint: DestHint,
        action: TransmissionAction,
        now: u64,
    ) -> TransmissionEntry {
        let log_id = PacketId::derive(
            b"mesh/txlog",
            &[
                packet_id.as_bytes(),
                &peer_hint.0,
                &[action.code()],
                &now.to_be_bytes(),
            ],
        );
        let mut material = Vec::with_capacity(16 + 16 + 8 + 1 + 8);
        material.extend_from_slice(log_id.as_bytes());
        material.extend_from_slice(packet_id.as_bytes());
        material.extend_from_slice(&peer_hint.0);
        material.push(action.code());
        material.extend_from_slice(&now.to_be_bytes());
        let signature = self.identity.sign(&material).to_vec();
        TransmissionEntry {
            log_id: log_id.0,
            packet_id,
            peer_hint,
            action: action.code(),
            timestamp: now,
            signature,
        }
    }

    /// Append a signed accountability record and propagate storage failure.
    fn log_tx(
        &mut self,
        packet_id: PacketId,
        peer_hint: DestHint,
        action: TransmissionAction,
        now: u64,
    ) -> Result<(), StoreError> {
        self.store.apply_atomic(&[StoreOp::LogTransmission(
            self.tx_entry(packet_id, peer_hint, action, now),
        )])?;
        Ok(())
    }

    /// Bloom filter of authenticated/local IDs this node has finished with
    /// (delivered, or originated locally). Advertising these lets peers stop
    /// re-offering packets this node already accepted. Unauthenticated,
    /// malformed, expired or merely relayed frames are never committed here.
    pub fn sync_summary(&self) -> SyncSummary {
        let mut ids = self.store.seen_ids();
        // Sorted insertion makes the Bloom bit pattern independent of hash-map
        // iteration order, so a seeded simulation is reproducible.
        ids.sort_unstable();
        let mut bloom = LayeredBloom::new();
        for id in &ids {
            bloom.insert(id);
        }
        SyncSummary::new(bloom, self.store.len())
    }

    /// Frames the peer's summary says it is missing, in aged-priority order.
    ///
    /// A quarter of the budget is reserved for the newest bundles. Without
    /// that reservation a node with a large relay queue would always spend its
    /// whole budget on older bundles and newly generated messages would never
    /// be forwarded.
    pub fn frames_for_peer(
        &mut self,
        peer_hint: DestHint,
        peer: &SyncSummary,
        now: u64,
        limit: usize,
    ) -> Result<Vec<Vec<u8>>, StoreError> {
        let cap = limit.min(self.config.max_frames_per_sync);
        if cap == 0 {
            return Ok(Vec::new());
        }

        let contact = {
            let counter = self.probes.entry(peer_hint).or_insert(0);
            *counter = counter.wrapping_add(1);
            *counter
        };

        // Take the bucket out so `self.emit` can borrow the router mutably.
        let mut limiter = self
            .limiters
            .remove(&peer_hint)
            .unwrap_or_else(|| LinkLimiter::per_minute(self.config.frames_per_minute));
        // Always restore the bucket, even if a storage error aborts the offer:
        // losing it would hand the peer a free fresh burst on the next contact.
        let result = (|| -> Result<Vec<Vec<u8>>, StoreError> {
            let mut sent = HashSet::new();
            let mut out = Vec::with_capacity(cap);
            let mut blocked: Vec<StoredBundle> = Vec::new();
            let mut blocked_ids: HashSet<PacketId> = HashSet::new();

            let fresh_quota = (cap / 4).max(1);
            let neighbors = self.store.neighbors();

            // Strategy scores the candidate set once; the loop below only spends
            // link budget on bundles the policy actually admits.
            let newest = self.store.newest(now, cap.saturating_mul(4));
            let mut fresh: Vec<(f32, StoredBundle)> = newest
                .into_iter()
                .filter_map(|bundle| {
                    self.strategy
                        .decide(&bundle, peer_hint, &neighbors)
                        .map(|decision| (decision.score, bundle))
                })
                .collect();
            fresh.sort_by(|a, b| {
                b.0.partial_cmp(&a.0)
                    .unwrap_or(std::cmp::Ordering::Equal)
                    .then_with(|| a.1.created_at.cmp(&b.1.created_at))
            });
            for (_, bundle) in fresh {
                if out.len() >= fresh_quota {
                    break;
                }
                if !self.admit(&bundle, peer_hint, &neighbors) {
                    continue;
                }
                if peer.bloom.may_contain(&bundle.packet_id) {
                    if blocked_ids.insert(bundle.packet_id) {
                        blocked.push(bundle);
                    }
                    continue;
                }
                if !limiter.try_take(now) {
                    break;
                }
                self.emit(bundle, &mut out, &mut sent, peer_hint, now)?;
            }

            let due_raw = self.store.due(now, cap.saturating_mul(8));
            let mut due: Vec<(f32, u8, StoredBundle)> = due_raw
                .into_iter()
                .filter_map(|bundle| {
                    self.strategy
                        .decide(&bundle, peer_hint, &neighbors)
                        .map(|decision| {
                            (
                                decision.score,
                                effective_priority(bundle.priority, bundle.created_at, now),
                                bundle,
                            )
                        })
                })
                .collect();
            due.sort_by(|a, b| {
                b.0.partial_cmp(&a.0)
                    .unwrap_or(std::cmp::Ordering::Equal)
                    .then_with(|| b.1.cmp(&a.1))
                    .then_with(|| a.2.created_at.cmp(&b.2.created_at))
            });
            for (_, _, bundle) in due {
                if out.len() >= cap {
                    break;
                }
                if sent.contains(&bundle.packet_id) {
                    continue;
                }
                if !self.admit(&bundle, peer_hint, &neighbors) {
                    continue;
                }
                if peer.bloom.may_contain(&bundle.packet_id) {
                    if blocked_ids.insert(bundle.packet_id) {
                        blocked.push(bundle);
                    }
                    continue;
                }
                if !limiter.try_take(now) {
                    break;
                }
                self.emit(bundle, &mut out, &mut sent, peer_hint, now)?;
            }

            // Deterministic probe: the epoch rotates which blocked bundle gets
            // re-sent, so a false positive cannot hide a message forever. It runs
            // on a fraction of contacts because most Bloom hits are true positives.
            if out.len() < cap && !blocked.is_empty() && contact % PROBE_EVERY_CONTACTS == 0 {
                let index = (now / PROBE_EPOCH_SECS) as usize % blocked.len();
                let bundle = blocked.swap_remove(index);
                if !sent.contains(&bundle.packet_id)
                    && self.admit(&bundle, peer_hint, &neighbors)
                    && limiter.try_take(now)
                {
                    self.emit(bundle, &mut out, &mut sent, peer_hint, now)?;
                }
            }
            Ok(out)
        })();

        self.limiters.insert(peer_hint, limiter);
        result
    }

    fn emit(
        &mut self,
        bundle: StoredBundle,
        out: &mut Vec<Vec<u8>>,
        sent: &mut HashSet<PacketId>,
        peer_hint: DestHint,
        now: u64,
    ) -> Result<(), StoreError> {
        if !sent.insert(bundle.packet_id) {
            return Ok(());
        }
        let ops = [
            StoreOp::SetStatus {
                packet_id: bundle.packet_id,
                status: BundleStatus::InTransit.code(),
            },
            StoreOp::LogTransmission(self.tx_entry(
                bundle.packet_id,
                peer_hint,
                TransmissionAction::Sent,
                now,
            )),
        ];
        match self.store.apply_atomic(&ops) {
            Ok(_) => {
                self.stats.frames_out += 1;
                self.stats.bytes_out += bundle.raw_frame.len() as u64;
                self.note_emitted(&bundle, peer_hint);
                out.push(bundle.raw_frame);
                Ok(())
            }
            Err(err) => {
                // No frame was emitted, so release the duplicate-guard slot.
                sent.remove(&bundle.packet_id);
                Err(err)
            }
        }
    }

    /// Periodic garbage collection. Run every ~15 minutes on device.
    pub fn maintenance(&mut self, now: u64) {
        self.stats.expired += self.store.prune_expired(now) as u64;
        self.store
            .prune_seen(now.saturating_sub(self.config.max_bundle_age_secs));
        self.prune_relay_seen(now.saturating_sub(self.config.relay_seen_ttl_secs));
        self.reassembler.prune(now, 300);

        // Forget links that have not been seen for an hour so a long-running
        // device does not accumulate buckets for every peer it ever met.
        let stale = now.saturating_sub(3_600);
        self.limiters
            .retain(|_, limiter| limiter.last_used() >= stale);
        self.probes
            .retain(|hint, _| self.limiters.contains_key(hint));

        let live: HashSet<PacketId> = self.store.ids().into_iter().collect();
        self.spray.retain(|id, _| live.contains(id));

        let mut guard = 0;
        while self.store.bytes() > self.config.max_store_bytes && guard < 1_024 {
            if self.store.evict_lowest(64) == 0 {
                break;
            }
            guard += 1;
        }
    }

    /// Return receipt frames addressed to `peer_hint` for immediate delivery
    /// on the current link. Receipts stay in the store for retry if this link
    /// drops, but must not wait for the next anti-entropy exchange: delaying
    /// them until the periodic Bloom sync made delivery ticks appear tens of
    /// seconds after the destination had already received the message.
    pub fn take_receipts_for(
        &mut self,
        peer_hint: DestHint,
        now: u64,
    ) -> Result<Vec<Vec<u8>>, StoreError> {
        let mut out = Vec::new();
        for bundle in self.store.due(now, 64) {
            if bundle.packet_type != PacketType::Receipt.as_u8() || bundle.dest_hint != peer_hint {
                continue;
            }
            let ops = [
                StoreOp::SetStatus {
                    packet_id: bundle.packet_id,
                    status: BundleStatus::InTransit.code(),
                },
                StoreOp::LogTransmission(self.tx_entry(
                    bundle.packet_id,
                    peer_hint,
                    TransmissionAction::Sent,
                    now,
                )),
            ];
            self.store.apply_atomic(&ops)?;
            self.stats.frames_out += 1;
            self.stats.bytes_out += bundle.raw_frame.len() as u64;
            self.note_emitted(&bundle, peer_hint);
            out.push(bundle.raw_frame);
        }
        Ok(out)
    }

    /// Seal a receipt for `ack_for` to `sender`, deriving its ID from the
    /// acked packet and our own hint: one receipt per acked packet, and
    /// reproducible in simulation.
    fn receipt_frame(&self, sender: &PublicIdentity, ack_for: PacketId, now: u64) -> Option<Frame> {
        let packet_id = PacketId::derive(
            b"mesh-receipt",
            &[ack_for.as_bytes(), &self.identity.dest_hint().0[..]],
        );
        let dest_hint = sender.dest_hint();
        let envelope = seal(
            &self.identity,
            sender,
            packet_id,
            dest_hint,
            PacketType::Receipt,
            CONTENT_RECEIPT,
            ack_for.as_bytes(),
            now,
        )
        .ok()?;
        Frame::new(
            PacketType::Receipt,
            Flags::default(),
            self.config.default_ttl,
            dest_hint,
            packet_id,
            now,
            envelope.encode(),
        )
        .ok()
    }
}

/// Stable per-peer conversation id, sorted so both directions land in one
/// thread on every device.
fn conversation_id(a: &[u8; 32], b: &[u8; 32]) -> [u8; 16] {
    let (lo, hi) = if a <= b { (a, b) } else { (b, a) };
    PacketId::derive(b"mesh/conversation", &[lo, hi]).0
}

#[derive(Debug, Error)]
pub enum RouterError {
    #[error(transparent)]
    Crypto(#[from] CryptoError),
    #[error(transparent)]
    Protocol(#[from] ProtocolError),
    #[error(transparent)]
    Store(#[from] StoreError),
}

/// Convenience for callers that only have a hint.
pub fn hint_of(peer: &PublicIdentity) -> DestHint {
    peer.dest_hint()
}

#[cfg(test)]
mod tests {
    use super::*;
    use mesh_store::memory::MemoryStore;

    fn config() -> RouterConfig {
        RouterConfig {
            max_bundle_age_secs: 3_600,
            max_store_bytes: 1 << 20,
            ..RouterConfig::default()
        }
    }

    fn router(seed: u8) -> Router {
        Router::new(
            Identity::from_seeds([seed; 32], [seed.wrapping_add(1); 32]),
            Box::new(MemoryStore::new()),
            config(),
        )
    }

    fn drain(from: &mut Router, to: &mut Router, now: u64) -> Vec<IngestOutcome> {
        let summary = to.sync_summary();
        let frames = from
            .frames_for_peer(to.identity.dest_hint(), &summary, now, 64)
            .unwrap();
        frames.iter().map(|frame| to.ingest(frame, now)).collect()
    }

    #[test]
    fn delivers_direct_message() {
        let mut alice = router(1);
        let mut bob = router(2);
        let frame = alice
            .compose_direct(&bob.identity.public(), b"hello", 1_000, 7, false)
            .unwrap();
        assert!(alice.store_frame(&frame, 1_000, 50).unwrap());

        let outcomes = drain(&mut alice, &mut bob, 1_000);
        assert_eq!(outcomes.len(), 1);
        match &outcomes[0] {
            IngestOutcome::Delivered { message, .. } => {
                assert_eq!(message.body, b"hello");
                assert_eq!(message.sender, alice.identity.public());
            }
            other => panic!("expected delivery, got {other:?}"),
        }
    }

    #[test]
    fn relays_through_intermediate() {
        let mut alice = router(1);
        let mut relay = router(2);
        let mut carol = router(3);

        let frame = alice
            .compose_direct(&carol.identity.public(), b"multi-hop", 1_000, 7, false)
            .unwrap();
        alice.store_frame(&frame, 1_000, 50).unwrap();

        let hop1 = drain(&mut alice, &mut relay, 1_000);
        assert!(matches!(hop1[0], IngestOutcome::Stored { .. }));

        let hop2 = drain(&mut relay, &mut carol, 1_100);
        match &hop2[0] {
            IngestOutcome::Delivered { message, .. } => assert_eq!(message.body, b"multi-hop"),
            other => panic!("expected delivery, got {other:?}"),
        }
    }

    #[test]
    fn relay_burns_ttl_and_counts_hops() {
        let mut alice = router(1);
        let mut relay = router(2);
        let carol = router(3);

        let frame = alice
            .compose_direct(&carol.identity.public(), b"ttl", 1_000, 2, false)
            .unwrap();
        alice.store_frame(&frame, 1_000, 50).unwrap();

        drain(&mut alice, &mut relay, 1_000);
        let stored = relay.store.due(1_000, 10);
        assert_eq!(stored.len(), 1);
        assert_eq!(stored[0].ttl, 1, "relaying must decrement ttl");
        assert_eq!(stored[0].hop_count, 1, "relaying must count hops");
    }

    #[test]
    fn exhausted_ttl_is_dropped_at_the_next_relay() {
        let mut alice = router(1);
        let mut relay = router(2);
        let carol = router(3);
        let mut dave = router(4);

        let frame = alice
            .compose_direct(&carol.identity.public(), b"ttl", 1_000, 1, false)
            .unwrap();
        alice.store_frame(&frame, 1_000, 50).unwrap();
        drain(&mut alice, &mut relay, 1_000);
        assert_eq!(relay.store.due(1_000, 10)[0].ttl, 0);

        let summary = dave.sync_summary();
        let frames = relay
            .frames_for_peer(dave.identity.dest_hint(), &summary, 1_000, 64)
            .unwrap();
        match dave.ingest(&frames[0], 1_000) {
            IngestOutcome::Dropped { reason, .. } => assert_eq!(reason, DropReason::TtlExhausted),
            other => panic!("expected ttl exhaustion, got {other:?}"),
        }
    }

    #[test]
    fn dropped_unauthenticated_packets_are_not_advertised_as_seen() {
        let mut alice = router(1);
        let mut relay = router(2);
        let carol = router(3);
        let mut dave = router(4);

        let frame = alice
            .compose_direct(&carol.identity.public(), b"ttl", 1_000, 1, false)
            .unwrap();
        let packet_id = frame.header.packet_id;
        alice.store_frame(&frame, 1_000, 50).unwrap();
        drain(&mut alice, &mut relay, 1_000);

        let summary = dave.sync_summary();
        let frames = relay
            .frames_for_peer(dave.identity.dest_hint(), &summary, 1_000, 64)
            .unwrap();
        assert!(matches!(
            dave.ingest(&frames[0], 1_000),
            IngestOutcome::Dropped { .. }
        ));
        assert!(!dave.store.contains(&packet_id));
        assert_eq!(
            dave.store.seen_count(),
            0,
            "an unauthenticated dropped frame must not commit a seen ID"
        );
        assert!(
            !dave.sync_summary().bloom.may_contain(&packet_id),
            "unauthenticated dropped IDs must not be advertised"
        );
        // A later valid frame with the same ID is not suppressed.
        assert!(matches!(
            dave.ingest(&frame.encode(), 1_000),
            IngestOutcome::Stored { .. }
        ));
        assert_eq!(dave.store.seen_count(), 0, "relays never persist seen IDs");
    }

    #[test]
    fn malformed_and_expired_frames_do_not_poison_destination_dedup() {
        let alice = router(1);
        let mut bob = router(2);
        let frame = alice
            .compose_direct(&bob.identity.public(), b"valid", 1_000, 7, false)
            .unwrap();
        let packet_id = frame.header.packet_id;
        let dest = bob.identity.dest_hint();

        // Structurally valid outer frame whose sealed payload is bogus.
        let bogus = Frame::new(
            PacketType::Direct,
            Flags::default(),
            7,
            dest,
            packet_id,
            1_000,
            vec![0u8; 64],
        )
        .unwrap()
        .encode();
        assert!(matches!(
            bob.ingest(&bogus, 1_000),
            IngestOutcome::Dropped {
                reason: DropReason::BadFrame,
                ..
            }
        ));
        assert_eq!(bob.store.seen_count(), 0);

        // Valid sealed envelope with a tampered ciphertext/tag.
        let mut tampered = frame.encode();
        let last = tampered.len() - 1;
        tampered[last] ^= 0x01;
        assert!(matches!(
            bob.ingest(&tampered, 1_000),
            IngestOutcome::Dropped {
                reason: DropReason::BadFrame,
                ..
            }
        ));
        assert_eq!(bob.store.seen_count(), 0);

        // Expired copy of the valid frame.
        assert!(matches!(
            bob.ingest(&frame.encode(), 1_000 + 3_601),
            IngestOutcome::Dropped {
                reason: DropReason::Expired,
                ..
            }
        ));
        assert_eq!(bob.store.seen_count(), 0);
        assert!(!bob.sync_summary().bloom.may_contain(&packet_id));

        // Now the authentic frame arrives with the same packet ID.
        assert!(matches!(
            bob.ingest(&frame.encode(), 2_000),
            IngestOutcome::Delivered { .. }
        ));
        assert_eq!(bob.store.seen_count(), 1);
        assert!(bob.sync_summary().bloom.may_contain(&packet_id));

        // Once authenticated, a replay is still rejected as a duplicate.
        assert!(matches!(
            bob.ingest(&frame.encode(), 2_001),
            IngestOutcome::Duplicate { .. }
        ));
        assert_eq!(bob.store.seen_count(), 1);
    }

    #[test]
    fn relay_seen_cache_is_bounded_temporary_and_not_persisted() {
        let alice = router(1);
        let carol = router(3);
        let mut relay = Router::new(
            Identity::from_seeds([2; 32], [3; 32]),
            Box::new(MemoryStore::new()),
            RouterConfig {
                relay_seen_limit: 2,
                relay_seen_ttl_secs: 30,
                ..config()
            },
        );
        let dest = carol.identity.dest_hint();
        let mut ids = Vec::new();
        for n in 0..4u8 {
            let id = PacketId::derive(b"relay-cache-test", &[&[n]]);
            ids.push(id);
            let frame = alice
                .compose_direct_with_id(&carol.identity.public(), b"relay", id, 1_000, 7, false)
                .unwrap();
            assert!(matches!(
                relay.ingest(&frame.encode(), 1_000),
                IngestOutcome::Stored { .. }
            ));
        }
        assert_eq!(
            relay.store.seen_count(),
            0,
            "relays must not commit seen IDs to durable storage"
        );
        assert_eq!(relay.store.seen_count(), 0);
        assert!(
            relay.relay_seen.len() <= 2,
            "relay seen cache must be bounded"
        );
        // The most recent IDs are still suppressed while in the cache.
        let latest = alice
            .compose_direct_with_id(&carol.identity.public(), b"relay", ids[3], 1_000, 7, false)
            .unwrap();
        assert!(matches!(
            relay.ingest(&latest.encode(), 1_000),
            IngestOutcome::Duplicate { .. }
        ));

        // An expired relay cache entry no longer suppresses a packet once the
        // queued bundle is gone.
        relay.store.remove(&ids[2]);
        assert!(relay.relay_seen.contains_key(&ids[2]));
        relay.maintenance(1_031);
        assert!(!relay.relay_seen.contains_key(&ids[2]));
        assert!(relay.relay_seen.len() <= 2);
        let retry = alice
            .compose_direct_with_id(&carol.identity.public(), b"relay", ids[2], 1_000, 7, false)
            .unwrap();
        assert!(matches!(
            relay.ingest(&retry.encode(), 1_031),
            IngestOutcome::Stored { .. }
        ));
        let _ = dest;
    }

    #[test]
    fn expired_and_malformed_frames_do_not_suppress_relay_forwarding() {
        let alice = router(1);
        let carol = router(3);
        let mut relay = router(2);
        let id = PacketId::derive(b"relay-expiry-test", &[b"id"]);
        let frame = alice
            .compose_direct_with_id(&carol.identity.public(), b"later", id, 1_000, 7, false)
            .unwrap();

        // Expired first: dropped without entering the temporary seen cache.
        assert!(matches!(
            relay.ingest(&frame.encode(), 1_000 + 3_601),
            IngestOutcome::Dropped {
                reason: DropReason::Expired,
                ..
            }
        ));
        assert_eq!(relay.store.seen_count(), 0);
        assert!(relay.relay_seen.is_empty());

        // A later valid copy with the same ID is forwarded normally.
        assert!(matches!(
            relay.ingest(&frame.encode(), 1_005),
            IngestOutcome::Stored { .. }
        ));
    }

    #[test]
    fn suppresses_duplicates() {
        let mut alice = router(1);
        let mut bob = router(2);
        let frame = alice
            .compose_direct(&bob.identity.public(), b"once", 1_000, 7, false)
            .unwrap();
        alice.store_frame(&frame, 1_000, 50).unwrap();
        let encoded = frame.encode();

        assert!(matches!(
            bob.ingest(&encoded, 1_000),
            IngestOutcome::Delivered { .. }
        ));
        assert!(matches!(
            bob.ingest(&encoded, 1_001),
            IngestOutcome::Duplicate { .. }
        ));
    }

    #[test]
    fn per_link_limiter_caps_airtime() {
        let mut alice = Router::new(
            Identity::from_seeds([1; 32], [2; 32]),
            Box::new(MemoryStore::new()),
            RouterConfig {
                frames_per_minute: 3,
                max_frames_per_sync: 64,
                ..config()
            },
        );
        let bob = router(2);

        for n in 0..10u64 {
            let frame = alice
                .compose_direct(&bob.identity.public(), b"x", 1_000 + n, 7, false)
                .unwrap();
            alice.store_frame(&frame, 1_000, 50).unwrap();
        }

        let summary = bob.sync_summary();
        let hint = bob.identity.dest_hint();
        assert_eq!(
            alice
                .frames_for_peer(hint, &summary, 1_000, 64)
                .unwrap()
                .len(),
            3
        );
        assert!(
            alice
                .frames_for_peer(hint, &summary, 1_000, 64)
                .unwrap()
                .is_empty(),
            "a drained bucket must not refill within the same instant"
        );
        assert_eq!(
            alice
                .frames_for_peer(hint, &summary, 1_060, 64)
                .unwrap()
                .len(),
            3,
            "one minute refills the whole bucket"
        );
    }

    #[test]
    fn probes_a_bloom_blocked_bundle() {
        let mut alice = router(1);
        let bob = router(2);
        for n in 0..2u64 {
            let frame = alice
                .compose_direct(&bob.identity.public(), b"x", 1_000 + n, 7, false)
                .unwrap();
            alice.store_frame(&frame, 1_000, 50).unwrap();
        }

        // Pretend Bob already holds both IDs, so every candidate is blocked.
        let mut bloom = LayeredBloom::new();
        for bundle in alice.store.due(0, 10) {
            bloom.insert(&bundle.packet_id);
        }
        let summary = SyncSummary::new(bloom, 2);
        let hint = bob.identity.dest_hint();

        let mut first = Vec::new();
        for _ in 0..PROBE_EVERY_CONTACTS {
            first.extend(alice.frames_for_peer(hint, &summary, 0, 64).unwrap());
        }
        assert_eq!(first.len(), 1, "probe only on every Nth contact");

        let mut second = Vec::new();
        for _ in 0..PROBE_EVERY_CONTACTS {
            second.extend(
                alice
                    .frames_for_peer(hint, &summary, PROBE_EPOCH_SECS, 64)
                    .unwrap(),
            );
        }
        assert_eq!(second.len(), 1);
        assert_ne!(
            first[0], second[0],
            "the next epoch must probe a different bundle"
        );
    }

    #[test]
    fn drops_expired_frames() {
        let alice = router(1);
        let mut bob = router(2);
        let frame = alice
            .compose_direct(&bob.identity.public(), b"stale", 1_000, 7, false)
            .unwrap();
        let encoded = frame.encode();
        match bob.ingest(&encoded, 1_000 + 3_601) {
            IngestOutcome::Dropped { reason, .. } => assert_eq!(reason, DropReason::Expired),
            other => panic!("expected expiry, got {other:?}"),
        }
    }

    #[test]
    fn queues_delivery_receipt() {
        let mut alice = router(1);
        let mut bob = router(2);
        let frame = alice
            .compose_direct(&bob.identity.public(), b"ack me", 1_000, 7, true)
            .unwrap();
        alice.store_frame(&frame, 1_000, 50).unwrap();
        drain(&mut alice, &mut bob, 1_000);

        assert_eq!(bob.store.len(), 1);
        let receipt = &bob.store.due(1_000, 10)[0];
        assert_eq!(receipt.packet_type, PacketType::Receipt.as_u8());

        let outcomes = drain(&mut bob, &mut alice, 1_001);
        assert!(outcomes.iter().any(|outcome| matches!(
            outcome,
            IngestOutcome::Delivered { message, .. } if message.content_type == CONTENT_RECEIPT
        )));
    }
}
