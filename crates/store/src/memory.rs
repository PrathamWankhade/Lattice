use std::collections::{HashMap, HashSet};

use mesh_protocol::bundle::BundleStatus;
use mesh_protocol::ids::{DestHint, PacketId};

use crate::model::{
    BundleStore, MessageRecord, NeighborRecord, StoreError, StoreOp, StoredBundle,
    TransmissionEntry,
};

#[derive(Default)]
pub struct MemoryStore {
    bundles: HashMap<PacketId, StoredBundle>,
    seen: HashMap<PacketId, u64>,
    bytes: usize,
    logs: Vec<TransmissionEntry>,
    log_ids: HashSet<[u8; 16]>,
    neighbors: HashMap<[u8; 32], NeighborRecord>,
    messages: HashMap<[u8; 16], (MessageRecord, bool)>,
}

impl MemoryStore {
    pub fn new() -> Self {
        Self::default()
    }

    /// Committed messages, oldest first. Used by tests to assert transactional
    /// delivery and local-send commits.
    pub fn messages(&self) -> Vec<(MessageRecord, bool)> {
        let mut out: Vec<_> = self
            .messages
            .values()
            .map(|(record, confirmed)| (record.clone(), *confirmed))
            .collect();
        out.sort_by(|a, b| {
            a.0.created_at
                .cmp(&b.0.created_at)
                .then_with(|| a.0.msg_id.cmp(&b.0.msg_id))
        });
        out
    }
}

impl BundleStore for MemoryStore {
    fn insert(&mut self, bundle: StoredBundle) -> Result<bool, StoreError> {
        if self.bundles.contains_key(&bundle.packet_id) {
            return Ok(false);
        }
        self.bytes += bundle.raw_frame.len();
        self.bundles.insert(bundle.packet_id, bundle);
        Ok(true)
    }

    fn contains(&self, id: &PacketId) -> bool {
        self.bundles.contains_key(id)
    }

    fn get(&self, id: &PacketId) -> Option<StoredBundle> {
        self.bundles.get(id).cloned()
    }

    fn len(&self) -> usize {
        self.bundles.len()
    }

    fn bytes(&self) -> usize {
        self.bytes
    }

    fn ids(&self) -> Vec<PacketId> {
        self.bundles.keys().copied().collect()
    }

    fn set_status(&mut self, id: &PacketId, status: u8) -> bool {
        match self.bundles.get_mut(id) {
            Some(bundle) => {
                bundle.status = status;
                true
            }
            None => false,
        }
    }

    fn set_custody(&mut self, id: &PacketId, custody: bool) -> bool {
        match self.bundles.get_mut(id) {
            Some(bundle) => {
                bundle.custody = custody;
                true
            }
            None => false,
        }
    }

    fn custody_count(&self) -> usize {
        self.bundles
            .values()
            .filter(|bundle| bundle.custody)
            .count()
    }

    fn carrier_count(&self, id: &PacketId) -> usize {
        self.logs
            .iter()
            .filter(|entry| &entry.packet_id == id && entry.action != 2)
            .map(|entry| entry.peer_hint.0)
            .collect::<HashSet<_>>()
            .len()
    }

    fn bytes_for_dest(&self, dest: &DestHint) -> usize {
        self.bundles
            .values()
            .filter(|bundle| &bundle.dest_hint == dest)
            .map(|bundle| bundle.raw_frame.len())
            .sum()
    }

    fn seen_ids(&self) -> Vec<PacketId> {
        self.seen.keys().copied().collect()
    }

    fn due(&self, now: u64, limit: usize) -> Vec<StoredBundle> {
        let mut live: Vec<StoredBundle> = self
            .bundles
            .values()
            .filter(|bundle| {
                bundle.expires_at > now && bundle.status != BundleStatus::Delivered.code()
            })
            .cloned()
            .collect();
        live.sort_by(|a, b| {
            b.priority
                .cmp(&a.priority)
                .then_with(|| a.created_at.cmp(&b.created_at))
        });
        live.truncate(limit);
        live
    }

    fn newest(&self, now: u64, limit: usize) -> Vec<StoredBundle> {
        let mut live: Vec<StoredBundle> = self
            .bundles
            .values()
            .filter(|bundle| {
                bundle.expires_at > now && bundle.status != BundleStatus::Delivered.code()
            })
            .cloned()
            .collect();
        live.sort_by(|a, b| {
            b.created_at
                .cmp(&a.created_at)
                .then_with(|| b.packet_id.cmp(&a.packet_id))
        });
        live.truncate(limit);
        live
    }

    fn remove(&mut self, id: &PacketId) -> bool {
        match self.bundles.remove(id) {
            Some(bundle) => {
                self.bytes = self.bytes.saturating_sub(bundle.raw_frame.len());
                true
            }
            None => false,
        }
    }

    fn prune_expired(&mut self, now: u64) -> usize {
        let before = self.bundles.len();
        self.bundles.retain(|_, bundle| bundle.expires_at > now);
        let removed = before - self.bundles.len();
        if removed > 0 {
            self.bytes = self.bundles.values().map(|b| b.raw_frame.len()).sum();
        }
        removed
    }

    fn evict_lowest(&mut self, limit: usize) -> usize {
        let mut candidates: Vec<(u8, u8, u64, PacketId)> = self
            .bundles
            .values()
            .map(|b| (b.priority, b.hop_count, b.created_at, b.packet_id))
            .collect();
        candidates.sort_by(|a, b| {
            a.0.cmp(&b.0)
                .then_with(|| b.1.cmp(&a.1))
                .then_with(|| a.2.cmp(&b.2))
        });
        let mut removed = 0;
        for (_, _, _, id) in candidates.into_iter().take(limit) {
            if self.remove(&id) {
                removed += 1;
            }
        }
        removed
    }

    fn evict_dest_lowest(&mut self, dest: &DestHint, limit: usize) -> usize {
        let mut candidates: Vec<(u8, u8, u64, PacketId)> = self
            .bundles
            .values()
            .filter(|bundle| &bundle.dest_hint == dest)
            .map(|b| (b.priority, b.hop_count, b.created_at, b.packet_id))
            .collect();
        candidates.sort_by(|a, b| {
            a.0.cmp(&b.0)
                .then_with(|| b.1.cmp(&a.1))
                .then_with(|| a.2.cmp(&b.2))
        });
        let mut removed = 0;
        for (_, _, _, id) in candidates.into_iter().take(limit) {
            if self.remove(&id) {
                removed += 1;
            }
        }
        removed
    }

    fn mark_seen(&mut self, id: &PacketId, now: u64) -> bool {
        if self.seen.contains_key(id) {
            false
        } else {
            self.seen.insert(*id, now);
            true
        }
    }

    fn seen_count(&self) -> usize {
        self.seen.len()
    }

    fn prune_seen(&mut self, before: u64) -> usize {
        let old = self.seen.len();
        self.seen.retain(|_, seen_at| *seen_at >= before);
        old - self.seen.len()
    }

    fn log_transmission(&mut self, entry: &TransmissionEntry) -> Result<bool, StoreError> {
        if !self.log_ids.insert(entry.log_id) {
            return Ok(false);
        }
        self.logs.push(entry.clone());
        Ok(true)
    }

    fn transmission_logs(&self, limit: usize) -> Vec<TransmissionEntry> {
        let mut out = self.logs.clone();
        out.sort_by(|a, b| {
            b.timestamp
                .cmp(&a.timestamp)
                .then_with(|| b.log_id.cmp(&a.log_id))
        });
        out.truncate(limit);
        out
    }

    fn record_encounter(
        &mut self,
        peer_id: &[u8; 32],
        dest_hint: &[u8; 8],
        rssi: i32,
        now: u64,
    ) -> Result<f32, StoreError> {
        let record = self
            .neighbors
            .entry(*peer_id)
            .or_insert_with(|| NeighborRecord {
                peer_id: *peer_id,
                dest_hint: DestHint(*dest_hint),
                nickname: String::new(),
                trust_level: 0,
                last_seen_at: now,
                last_rssi: rssi,
                encounter_count: 0,
                delivery_predictability: 0.0,
            });
        // PRoPHET transitivity update: P = P + (1 - P) * P_init.
        let next = (record.delivery_predictability + (1.0 - record.delivery_predictability) * 0.75)
            .min(1.0);
        record.delivery_predictability = next;
        record.dest_hint = DestHint(*dest_hint);
        record.last_seen_at = now;
        record.last_rssi = rssi;
        record.encounter_count = record.encounter_count.saturating_add(1);
        Ok(next)
    }

    fn apply_atomic(&mut self, ops: &[StoreOp]) -> Result<bool, StoreError> {
        // Validate every conflict gate before mutating so the in-memory store
        // has the same rollback semantics as the SQLite transaction.
        let mut new_bundles: HashSet<PacketId> = HashSet::new();
        let mut new_seen: HashSet<PacketId> = HashSet::new();
        for op in ops {
            match op {
                StoreOp::InsertBundle(bundle) => {
                    if self.bundles.contains_key(&bundle.packet_id)
                        || !new_bundles.insert(bundle.packet_id)
                    {
                        return Ok(false);
                    }
                }
                StoreOp::MarkSeen { packet_id, .. } => {
                    if self.seen.contains_key(packet_id) || !new_seen.insert(*packet_id) {
                        return Ok(false);
                    }
                }
                _ => {}
            }
        }

        for op in ops {
            match op {
                StoreOp::InsertBundle(bundle) | StoreOp::StoreBundle(bundle) => {
                    if let std::collections::hash_map::Entry::Vacant(slot) =
                        self.bundles.entry(bundle.packet_id)
                    {
                        self.bytes += bundle.raw_frame.len();
                        slot.insert(bundle.clone());
                    }
                }
                StoreOp::MarkSeen { packet_id, now } => {
                    self.seen.insert(*packet_id, *now);
                }
                StoreOp::SetStatus { packet_id, status } => {
                    if let Some(bundle) = self.bundles.get_mut(packet_id) {
                        bundle.status = *status;
                    }
                }
                StoreOp::SetCustody { packet_id, custody } => {
                    if let Some(bundle) = self.bundles.get_mut(packet_id) {
                        bundle.custody = *custody;
                    }
                }
                StoreOp::LogTransmission(entry) => {
                    if self.log_ids.insert(entry.log_id) {
                        self.logs.push(entry.clone());
                    }
                }
                StoreOp::InsertMessage(record) => {
                    self.messages
                        .entry(record.msg_id)
                        .or_insert_with(|| (record.clone(), false));
                }
                StoreOp::ConfirmMessage(msg_id) => {
                    if let Some((_, confirmed)) = self.messages.get_mut(msg_id) {
                        *confirmed = true;
                    }
                }
            }
        }
        Ok(true)
    }

    fn neighbors(&self) -> Vec<NeighborRecord> {
        let mut out: Vec<NeighborRecord> = self.neighbors.values().cloned().collect();
        out.sort_by(|a, b| {
            b.delivery_predictability
                .partial_cmp(&a.delivery_predictability)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| b.last_seen_at.cmp(&a.last_seen_at))
        });
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use mesh_protocol::ids::DestHint;

    fn bundle(n: u8, priority: u8, expires_at: u64) -> StoredBundle {
        let mut packet_id = [0u8; 16];
        packet_id[0] = n;
        packet_id[1] = priority;
        StoredBundle {
            packet_id: PacketId(packet_id),
            dest_hint: DestHint([1u8; 8]),
            source_hint: DestHint::broadcast(),
            packet_type: 3,
            ttl: 7,
            max_hops: 7,
            hop_count: 0,
            priority,
            status: BundleStatus::Pending.code(),
            custody: false,
            raw_frame: vec![n; 100],
            expires_at,
            created_at: 10,
        }
    }

    #[test]
    fn insert_dedup_and_expiry() {
        let mut store = MemoryStore::new();
        assert!(store.insert(bundle(1, 50, 100)).unwrap());
        assert!(!store.insert(bundle(1, 50, 100)).unwrap());
        assert_eq!(store.len(), 1);
        assert_eq!(store.bytes(), 100);
        assert_eq!(store.due(0, 10).len(), 1);
        assert_eq!(store.due(100, 10).len(), 0);
        assert_eq!(store.prune_expired(100), 1);
        assert_eq!(store.len(), 0);
        assert_eq!(store.bytes(), 0);
    }

    #[test]
    fn due_orders_by_priority_then_age() {
        let mut store = MemoryStore::new();
        store.insert(bundle(1, 10, 100)).unwrap();
        store.insert(bundle(2, 90, 100)).unwrap();
        store.insert(bundle(3, 50, 100)).unwrap();
        let due = store.due(0, 10);
        assert_eq!(due[0].priority, 90);
        assert_eq!(due[1].priority, 50);
        assert_eq!(due[2].priority, 10);
    }

    #[test]
    fn evicts_lowest_priority() {
        let mut store = MemoryStore::new();
        store.insert(bundle(1, 10, 100)).unwrap();
        store.insert(bundle(2, 90, 100)).unwrap();
        assert_eq!(store.evict_lowest(1), 1);
        assert_eq!(store.len(), 1);
        assert_eq!(store.due(0, 10)[0].priority, 90);
    }

    #[test]
    fn eviction_prefers_high_hop_count_within_a_priority_band() {
        let mut store = MemoryStore::new();
        let mut fresh = bundle(1, 50, 100);
        fresh.hop_count = 1;
        let mut travelled = bundle(2, 50, 100);
        travelled.hop_count = 5;
        store.insert(fresh).unwrap();
        store.insert(travelled).unwrap();
        assert_eq!(store.evict_lowest(1), 1);
        assert_eq!(store.len(), 1);
        assert_eq!(
            store.due(0, 10)[0].packet_id,
            PacketId({
                let mut id = [0u8; 16];
                id[0] = 1;
                id[1] = 50;
                id
            })
        );
    }

    #[test]
    fn newest_returns_recent_first() {
        let mut store = MemoryStore::new();
        for n in 0..5u8 {
            let mut b = bundle(n, 50, 10_000);
            b.created_at = 100 + n as u64;
            store.insert(b).unwrap();
        }
        let newest = store.newest(0, 3);
        assert_eq!(newest.len(), 3);
        assert_eq!(newest[0].created_at, 104);
        assert_eq!(newest[2].created_at, 102);
        assert!(store.newest(20_000, 3).is_empty());
    }

    #[test]
    fn seen_is_first_wins() {
        let mut store = MemoryStore::new();
        let id = PacketId::new_v7(1);
        assert!(store.mark_seen(&id, 5));
        assert!(!store.mark_seen(&id, 6));
        assert_eq!(store.seen_count(), 1);
        assert_eq!(store.prune_seen(6), 1);
    }

    #[test]
    fn per_destination_quota_and_eviction() {
        let mut store = MemoryStore::new();
        let dest = DestHint([1u8; 8]);
        for n in 0..4u8 {
            let mut b = bundle(n, 50, 10_000);
            b.dest_hint = dest;
            store.insert(b).unwrap();
        }
        assert_eq!(store.bytes_for_dest(&dest), 400);
        assert_eq!(store.evict_dest_lowest(&dest, 2), 2);
        assert_eq!(store.bytes_for_dest(&dest), 200);
        assert_eq!(store.len(), 2);
    }

    #[test]
    fn transmission_log_is_idempotent_and_newest_first() {
        let mut store = MemoryStore::new();
        let mut entry = TransmissionEntry {
            log_id: [1u8; 16],
            packet_id: PacketId::new_v7(1),
            peer_hint: DestHint([2u8; 8]),
            action: 1,
            timestamp: 10,
            signature: vec![0u8; 64],
        };
        assert!(store.log_transmission(&entry).unwrap());
        assert!(!store.log_transmission(&entry).unwrap());
        entry.log_id = [2u8; 16];
        entry.timestamp = 20;
        assert!(store.log_transmission(&entry).unwrap());
        let logs = store.transmission_logs(10);
        assert_eq!(logs.len(), 2);
        assert_eq!(logs[0].timestamp, 20);
    }

    #[test]
    fn carrier_count_tracks_distinct_links_not_frames() {
        let mut store = MemoryStore::new();
        let packet = PacketId::new_v7(42);
        let make = |log: u8, peer: u8, action: u8| TransmissionEntry {
            log_id: [log; 16],
            packet_id: packet,
            peer_hint: DestHint([peer; 8]),
            action,
            timestamp: log as u64,
            signature: vec![0u8; 64],
        };
        // Two distinct carriers, one repeated frame, and one failed offer.
        assert!(store.log_transmission(&make(1, 7, 0)).unwrap());
        assert!(store.log_transmission(&make(2, 7, 3)).unwrap());
        assert!(store.log_transmission(&make(3, 9, 1)).unwrap());
        assert!(store.log_transmission(&make(4, 11, 2)).unwrap());
        assert_eq!(store.carrier_count(&packet), 2);
        assert_eq!(store.carrier_count(&PacketId::new_v7(43)), 0);
    }

    #[test]
    fn encounters_raise_predictability() {
        let mut store = MemoryStore::new();
        let peer = [7u8; 32];
        let hint = [3u8; 8];
        let first = store.record_encounter(&peer, &hint, -70, 100).unwrap();
        let second = store.record_encounter(&peer, &hint, -60, 200).unwrap();
        assert!(first > 0.0);
        assert!(second > first);
        assert!(second <= 1.0);
        let neighbors = store.neighbors();
        assert_eq!(neighbors.len(), 1);
        assert_eq!(neighbors[0].encounter_count, 2);
        assert_eq!(neighbors[0].last_rssi, -60);
    }

    #[test]
    fn atomic_commit_gates_roll_back_and_receipts_confirm() {
        let mut store = MemoryStore::new();
        let existing = bundle(1, 50, 10_000);
        let existing_id = existing.packet_id;
        store.insert(existing).unwrap();
        store.mark_seen(&existing_id, 1);
        let fresh = bundle(2, 50, 10_000);
        let fresh_id = fresh.packet_id;

        // Conflict on the second operation must not leave the first applied.
        let conflict = [
            StoreOp::InsertBundle(fresh.clone()),
            StoreOp::MarkSeen {
                packet_id: existing_id,
                now: 10,
            },
        ];
        assert!(!store.apply_atomic(&conflict).unwrap());
        assert!(!store.contains(&fresh_id));
        assert_eq!(store.seen_count(), 1);

        let msg = MessageRecord {
            msg_id: [0x12u8; 16],
            conv_id: [0x13u8; 16],
            sender_id: [0x14u8; 32],
            peer_id: [0x15u8; 32],
            body: "hello".into(),
            created_at: 10,
        };
        let log = TransmissionEntry {
            log_id: [0x16u8; 16],
            packet_id: fresh_id,
            peer_hint: DestHint([1u8; 8]),
            action: 1,
            timestamp: 10,
            signature: vec![0u8; 64],
        };
        let commit = [
            StoreOp::InsertBundle(fresh),
            StoreOp::MarkSeen {
                packet_id: fresh_id,
                now: 10,
            },
            StoreOp::InsertMessage(msg.clone()),
            StoreOp::LogTransmission(log),
        ];
        assert!(store.apply_atomic(&commit).unwrap());
        assert!(store.contains(&fresh_id));
        assert_eq!(store.messages().len(), 1);
        assert!(!store.messages()[0].1);
        assert!(!store.apply_atomic(&commit).unwrap(), "duplicate gate");

        let confirm = [
            StoreOp::ConfirmMessage(msg.msg_id),
            StoreOp::MarkSeen {
                packet_id: PacketId([0x17u8; 16]),
                now: 20,
            },
        ];
        assert!(store.apply_atomic(&confirm).unwrap());
        assert!(store.messages()[0].1);
        assert!(store.apply_atomic(&confirm).unwrap() == false);
        assert_eq!(store.messages().len(), 1);
    }

    #[test]
    fn delivered_bundles_leave_the_relay_queue() {
        let mut store = MemoryStore::new();
        let b = bundle(1, 50, 10_000);
        let id = b.packet_id;
        store.insert(b).unwrap();
        assert_eq!(store.due(0, 10).len(), 1);
        assert!(store.set_status(&id, BundleStatus::Delivered.code()));
        assert_eq!(store.due(0, 10).len(), 0);
    }
}
