//! Fragment/reassembly for links whose payload budget is smaller than a frame.
//!
//! Fragment payload layout (24-byte header):
//!
//! ```text
//! | msg_id (16) | chunk_index (2) | total_chunks (2) | crc32 (4) | data |
//! ```
//!
//! `crc32` covers the *whole* original payload and is repeated in every
//! fragment so a receiver can validate before committing the reassembled frame.

use std::collections::HashMap;

use thiserror::Error;

use crate::ids::{PacketId, PeerId};

pub const FRAG_HEADER_LEN: usize = 24;

/// Upper bound on fragments per message. 4,096 fragments is a 4 MB message at
/// 1 KB chunks and stops a single 24-byte fragment from reserving a huge
/// reassembly vector.
pub const MAX_FRAGMENTS: u16 = 4_096;

/// Default cap on simultaneous partial messages across all peers.
pub const DEFAULT_MAX_MESSAGES: usize = 64;
/// Default cap on simultaneous partial messages from one peer.
pub const DEFAULT_MAX_MESSAGES_PER_PEER: usize = 16;
/// Hard cap on one message's `parts` index metadata. At the 4,096 fragment
/// ceiling this is 96 KiB of bookkeeping; the aggregate metadata budget is
/// enforced separately by [`ReassemblyLimits`].
pub const MAX_METADATA_BYTES_PER_MESSAGE: usize =
    MAX_FRAGMENTS as usize * std::mem::size_of::<Option<Vec<u8>>>();

/// Split `payload` into fragments whose total size (header + data) is at most
/// `budget` bytes.
pub fn fragment(
    msg_id: PacketId,
    payload: &[u8],
    budget: usize,
) -> Result<Vec<Vec<u8>>, FragmentError> {
    if budget <= FRAG_HEADER_LEN {
        return Err(FragmentError::BudgetTooSmall { budget });
    }
    let chunk_size = budget - FRAG_HEADER_LEN;
    let crc = crc32fast::hash(payload);
    let total = payload.len().div_ceil(chunk_size).max(1);
    if total > MAX_FRAGMENTS as usize {
        return Err(FragmentError::TooManyFragments(total));
    }

    let mut out = Vec::with_capacity(total);
    if payload.is_empty() {
        out.push(encode_fragment(msg_id, 0, 1, crc, &[]));
        return Ok(out);
    }

    for (index, chunk) in payload.chunks(chunk_size).enumerate() {
        out.push(encode_fragment(
            msg_id,
            index as u16,
            total as u16,
            crc,
            chunk,
        ));
    }
    Ok(out)
}

fn encode_fragment(msg_id: PacketId, index: u16, total: u16, crc: u32, data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(FRAG_HEADER_LEN + data.len());
    out.extend_from_slice(msg_id.as_bytes());
    out.extend_from_slice(&index.to_be_bytes());
    out.extend_from_slice(&total.to_be_bytes());
    out.extend_from_slice(&crc.to_be_bytes());
    out.extend_from_slice(data);
    out
}

/// Progress snapshot for an in-flight reassembly. Used to request only the
/// missing chunks after a link drop instead of restarting the transfer.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FragmentProgress {
    pub msg_id: PacketId,
    pub total: u16,
    pub received: Vec<u16>,
    pub missing: Vec<u16>,
}

/// A selective-repeat request: "send me these chunk indices for this message".
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FragmentRequest {
    pub msg_id: PacketId,
    pub missing: Vec<u16>,
}

impl FragmentRequest {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(18 + self.missing.len() * 2);
        out.extend_from_slice(self.msg_id.as_bytes());
        out.extend_from_slice(&(self.missing.len() as u16).to_be_bytes());
        for index in &self.missing {
            out.extend_from_slice(&index.to_be_bytes());
        }
        out
    }

    pub fn decode(bytes: &[u8]) -> Option<Self> {
        if bytes.len() < 18 {
            return None;
        }
        let msg_id = PacketId::from_slice(&bytes[..16])?;
        let count = u16::from_be_bytes([bytes[16], bytes[17]]) as usize;
        if bytes.len() != 18 + count * 2 {
            return None;
        }
        let mut missing = Vec::with_capacity(count);
        for chunk in bytes[18..].as_chunks::<2>().0 {
            missing.push(u16::from_be_bytes([chunk[0], chunk[1]]));
        }
        Some(Self { msg_id, missing })
    }
}

/// Quotas for the bounded reassembly buffer.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReassemblyLimits {
    /// Aggregate data + per-message metadata cost across all pending messages.
    pub max_bytes: usize,
    /// Aggregate per-message index overhead across all pending messages.
    pub max_metadata_bytes: usize,
    /// Maximum simultaneous partial messages across all peers.
    pub max_messages: usize,
    /// Maximum simultaneous partial messages from one caller-identified peer.
    pub max_messages_per_peer: usize,
}

impl ReassemblyLimits {
    pub fn new(max_bytes: usize) -> Self {
        Self {
            max_bytes,
            max_metadata_bytes: max_bytes.min(1024 * 1024),
            max_messages: DEFAULT_MAX_MESSAGES,
            max_messages_per_peer: DEFAULT_MAX_MESSAGES_PER_PEER,
        }
    }
}

struct Pending {
    origin: PeerId,
    total: u16,
    crc: u32,
    parts: Vec<Option<Vec<u8>>>,
    received: usize,
    bytes: usize,
    /// Cost of the `parts` vector itself, charged against the buffer limit so
    /// a claimed `total` cannot allocate for free.
    overhead: usize,
    updated_at: u64,
}

/// Bounded in-memory staging buffer. Nothing is committed to SQLite until the
/// full payload passes the CRC check.
pub struct Reassembler {
    pending: HashMap<PacketId, Pending>,
    buffered_bytes: usize,
    metadata_bytes: usize,
    limits: ReassemblyLimits,
}

impl Reassembler {
    pub fn new(max_bytes: usize) -> Self {
        Self::with_limits(ReassemblyLimits::new(max_bytes))
    }

    pub fn with_limits(limits: ReassemblyLimits) -> Self {
        Self {
            pending: HashMap::new(),
            buffered_bytes: 0,
            metadata_bytes: 0,
            limits,
        }
    }

    pub fn limits(&self) -> &ReassemblyLimits {
        &self.limits
    }

    /// Feed one link fragment received from `origin`.
    ///
    /// `origin` binds a partial message to the link peer that started it: a
    /// different peer cannot complete, poison or cancel another peer's pending
    /// message by reusing its packet ID. Per-peer and global in-flight message
    /// quotas and metadata caps bound memory even under a fragment flood.
    pub fn push(
        &mut self,
        origin: &PeerId,
        fragment: &[u8],
        now: u64,
    ) -> Result<Option<Vec<u8>>, FragmentError> {
        if fragment.len() < FRAG_HEADER_LEN {
            return Err(FragmentError::Truncated(fragment.len()));
        }
        let msg_id = PacketId::from_slice(&fragment[..16])
            .ok_or(FragmentError::Truncated(fragment.len()))?;
        let index = u16::from_be_bytes([fragment[16], fragment[17]]);
        let total = u16::from_be_bytes([fragment[18], fragment[19]]);
        let crc = u32::from_be_bytes([fragment[20], fragment[21], fragment[22], fragment[23]]);

        if total == 0 || index >= total {
            return Err(FragmentError::IndexOutOfRange { index, total });
        }
        if total > MAX_FRAGMENTS {
            return Err(FragmentError::TooManyFragments(total as usize));
        }

        if let Some(existing) = self.pending.get(&msg_id) {
            if existing.origin != *origin {
                return Err(FragmentError::PeerMismatch);
            }
            if existing.total != total || existing.crc != crc {
                self.take_pending(&msg_id);
                return Err(FragmentError::Inconsistent);
            }
        }

        let is_new = !self.pending.contains_key(&msg_id);
        if is_new {
            if self.pending.len() >= self.limits.max_messages {
                return Err(FragmentError::MessageQuotaExceeded);
            }
            let peer_pending = self
                .pending
                .values()
                .filter(|pending| pending.origin == *origin)
                .count();
            if peer_pending >= self.limits.max_messages_per_peer {
                return Err(FragmentError::PeerQuotaExceeded);
            }
            let overhead = total as usize * std::mem::size_of::<Option<Vec<u8>>>();
            if overhead > MAX_METADATA_BYTES_PER_MESSAGE {
                return Err(FragmentError::MetadataLimit);
            }
            if self.buffered_bytes.saturating_add(overhead) > self.limits.max_bytes {
                return Err(FragmentError::BufferLimit);
            }
            if overhead > self.limits.max_metadata_bytes
                || self.metadata_bytes.saturating_add(overhead) > self.limits.max_metadata_bytes
            {
                return Err(FragmentError::MetadataLimit);
            }
            self.buffered_bytes += overhead;
            self.metadata_bytes += overhead;
            self.pending.insert(
                msg_id,
                Pending {
                    origin: *origin,
                    total,
                    crc,
                    parts: vec![None; total as usize],
                    received: 0,
                    bytes: 0,
                    overhead,
                    updated_at: now,
                },
            );
        }

        let entry = self
            .pending
            .get_mut(&msg_id)
            .ok_or(FragmentError::Inconsistent)?;
        let data = &fragment[FRAG_HEADER_LEN..];
        let newly_inserted = entry.parts[index as usize].is_none();
        if newly_inserted {
            entry.parts[index as usize] = Some(data.to_vec());
            entry.received += 1;
            entry.bytes += data.len();
            entry.updated_at = now;
            self.buffered_bytes += data.len();
        }
        let complete = entry.received == entry.total as usize;

        if self.buffered_bytes > self.limits.max_bytes {
            self.take_pending(&msg_id);
            return Err(FragmentError::BufferLimit);
        }
        if !complete {
            return Ok(None);
        }

        let pending = self.take_pending(&msg_id).expect("pending entry present");
        let mut out = Vec::with_capacity(pending.bytes);
        for part in pending.parts {
            out.extend_from_slice(part.as_deref().unwrap_or(&[]));
        }
        let actual = crc32fast::hash(&out);
        if actual != pending.crc {
            return Err(FragmentError::CrcMismatch {
                expected: pending.crc,
                actual,
            });
        }
        Ok(Some(out))
    }

    /// Drop partial messages that have not seen activity within `timeout_secs`.
    pub fn prune(&mut self, now: u64, timeout_secs: u64) -> usize {
        let stale: Vec<PacketId> = self
            .pending
            .iter()
            .filter(|(_, pending)| now.saturating_sub(pending.updated_at) > timeout_secs)
            .map(|(id, _)| *id)
            .collect();
        for id in &stale {
            self.take_pending(id);
        }
        stale.len()
    }

    pub fn pending_count(&self) -> usize {
        self.pending.len()
    }

    /// Snapshot every partially received message.
    ///
    /// The UI needs this to show "N of M chunks received" without knowing the
    /// message id up front: the set of pending ids is an internal detail of the
    /// reassembler, and a caller that only has a bundle id cannot derive it.
    pub fn pending_snapshots(&self) -> Vec<FragmentProgress> {
        self.pending
            .keys()
            .filter_map(|id| self.progress(id))
            .collect()
    }

    pub fn buffered_bytes(&self) -> usize {
        self.buffered_bytes
    }

    /// Chunks still outstanding for a partially received message.
    pub fn missing(&self, id: &PacketId) -> Vec<u16> {
        match self.pending.get(id) {
            Some(pending) => pending
                .parts
                .iter()
                .enumerate()
                .filter_map(|(index, part)| part.is_none().then_some(index as u16))
                .collect(),
            None => Vec::new(),
        }
    }

    /// Full progress snapshot, including the total and received chunk indices.
    pub fn progress(&self, id: &PacketId) -> Option<FragmentProgress> {
        let pending = self.pending.get(id)?;
        let received: Vec<u16> = pending
            .parts
            .iter()
            .enumerate()
            .filter_map(|(index, part)| part.is_some().then_some(index as u16))
            .collect();
        let missing: Vec<u16> = pending
            .parts
            .iter()
            .enumerate()
            .filter_map(|(index, part)| part.is_none().then_some(index as u16))
            .collect();
        Some(FragmentProgress {
            msg_id: *id,
            total: pending.total,
            received,
            missing,
        })
    }

    /// Build a selective-repeat request for a partial message.
    pub fn request_missing(&self, id: &PacketId) -> Option<FragmentRequest> {
        let progress = self.progress(id)?;
        if progress.missing.is_empty() {
            return None;
        }
        Some(FragmentRequest {
            msg_id: *id,
            missing: progress.missing,
        })
    }

    fn take_pending(&mut self, id: &PacketId) -> Option<Pending> {
        let pending = self.pending.remove(id)?;
        self.buffered_bytes = self
            .buffered_bytes
            .saturating_sub(pending.bytes + pending.overhead);
        self.metadata_bytes = self.metadata_bytes.saturating_sub(pending.overhead);
        Some(pending)
    }
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum FragmentError {
    #[error("fragment budget {budget} too small (must exceed {min})", min = FRAG_HEADER_LEN)]
    BudgetTooSmall { budget: usize },
    #[error("fragment truncated: {0} bytes")]
    Truncated(usize),
    #[error("fragment index {index} out of range for {total} chunks")]
    IndexOutOfRange { index: u16, total: u16 },
    #[error("inconsistent fragment metadata")]
    Inconsistent,
    #[error("too many fragments: {0}")]
    TooManyFragments(usize),
    #[error("crc mismatch: expected {expected:#010x}, got {actual:#010x}")]
    CrcMismatch { expected: u32, actual: u32 },
    #[error("reassembly buffer limit exceeded")]
    BufferLimit,
    #[error("reassembly metadata limit exceeded")]
    MetadataLimit,
    #[error("too many partial messages in flight")]
    MessageQuotaExceeded,
    #[error("too many partial messages in flight from this peer")]
    PeerQuotaExceeded,
    #[error("fragment belongs to a pending message from another peer")]
    PeerMismatch,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn id() -> PacketId {
        PacketId::new_v7(1_700_000_000_000)
    }

    fn peer(byte: u8) -> PeerId {
        PeerId([byte; 32])
    }

    fn partial(seed: u64) -> Vec<u8> {
        let payload = vec![3u8; 300];
        let msg_id = PacketId::derive(b"fragment-test", &[&seed.to_be_bytes()]);
        fragment(msg_id, &payload, 100).unwrap().remove(0)
    }

    #[test]
    fn roundtrip_across_small_budget() {
        let payload: Vec<u8> = (0..1_000u32).map(|n| n as u8).collect();
        let parts = fragment(id(), &payload, 100).unwrap();
        assert!(parts.iter().all(|p| p.len() <= 100));
        assert_eq!(parts.len(), 14);

        let mut reassembler = Reassembler::new(1 << 20);
        let mut result = None;
        for part in parts {
            result = reassembler.push(&peer(1), &part, 10).unwrap();
        }
        assert_eq!(result.unwrap(), payload);
    }

    #[test]
    fn handles_empty_payload() {
        let parts = fragment(id(), &[], 64).unwrap();
        assert_eq!(parts.len(), 1);
        let mut reassembler = Reassembler::new(1024);
        assert_eq!(
            reassembler.push(&peer(1), &parts[0], 0).unwrap(),
            Some(Vec::new())
        );
    }

    #[test]
    fn detects_corruption() {
        let payload = vec![7u8; 500];
        let mut parts = fragment(id(), &payload, 100).unwrap();
        let last = parts.last_mut().unwrap();
        last[FRAG_HEADER_LEN] ^= 0xff;

        let mut reassembler = Reassembler::new(1 << 20);
        let mut error = None;
        for part in parts {
            match reassembler.push(&peer(1), &part, 0) {
                Ok(_) => {}
                Err(e) => {
                    error = Some(e);
                    break;
                }
            }
        }
        assert!(matches!(error, Some(FragmentError::CrcMismatch { .. })));
    }

    #[test]
    fn rejects_tiny_budget() {
        assert_eq!(
            fragment(id(), &[1, 2, 3], FRAG_HEADER_LEN).unwrap_err(),
            FragmentError::BudgetTooSmall {
                budget: FRAG_HEADER_LEN
            }
        );
    }

    #[test]
    fn enforces_buffer_limit() {
        let payload = vec![1u8; 10_000];
        let parts = fragment(id(), &payload, 100).unwrap();
        let mut reassembler = Reassembler::new(256);
        let mut error = None;
        for part in parts {
            if let Err(e) = reassembler.push(&peer(1), &part, 0) {
                error = Some(e);
                break;
            }
        }
        assert_eq!(error, Some(FragmentError::BufferLimit));
    }

    #[test]
    fn rejects_absurd_fragment_count() {
        let mut frag = vec![0u8; FRAG_HEADER_LEN];
        frag[..16].copy_from_slice(id().as_bytes());
        frag[18..20].copy_from_slice(&(MAX_FRAGMENTS + 1).to_be_bytes());

        let mut reassembler = Reassembler::new(1 << 20);
        assert!(matches!(
            reassembler.push(&peer(1), &frag, 0),
            Err(FragmentError::TooManyFragments(_))
        ));
    }

    #[test]
    fn charges_fragment_metadata_to_the_buffer() {
        let mut frag = vec![0u8; FRAG_HEADER_LEN];
        frag[..16].copy_from_slice(id().as_bytes());
        frag[18..20].copy_from_slice(&1_000u16.to_be_bytes());

        // One empty fragment claiming 1,000 parts must exceed a tiny buffer.
        let mut reassembler = Reassembler::new(1_024);
        assert_eq!(
            reassembler.push(&peer(1), &frag, 0).unwrap_err(),
            FragmentError::BufferLimit
        );
        assert_eq!(reassembler.buffered_bytes(), 0);
    }

    #[test]
    fn reports_missing_chunks_for_selective_repeat() {
        let payload = vec![9u8; 300];
        let msg_id = id();
        let parts = fragment(msg_id, &payload, 100).unwrap();
        assert!(parts.len() > 2);
        let mut reassembler = Reassembler::new(1 << 20);
        // Deliver every other chunk, simulating a link that dropped mid-flight.
        for (index, part) in parts.iter().enumerate() {
            if index % 2 == 0 {
                assert_eq!(reassembler.push(&peer(1), part, 0).unwrap(), None);
            }
        }
        let missing = reassembler.missing(&msg_id);
        assert_eq!(missing.len(), parts.len() / 2);
        let progress = reassembler.progress(&msg_id).unwrap();
        assert_eq!(progress.total as usize, parts.len());
        assert_eq!(progress.missing, missing);
        assert_eq!(
            progress.received.len() + progress.missing.len(),
            parts.len()
        );

        let request = reassembler.request_missing(&msg_id).unwrap();
        let decoded = FragmentRequest::decode(&request.encode()).unwrap();
        assert_eq!(decoded, request);

        // Deliver only the missing chunks; reassembly completes.
        let mut result = None;
        for index in missing {
            result = reassembler
                .push(&peer(1), &parts[index as usize], 1)
                .unwrap();
        }
        assert_eq!(result, Some(payload));
    }

    #[test]
    fn complete_message_has_no_request() {
        let msg_id = id();
        let parts = fragment(msg_id, b"short", 64).unwrap();
        let mut reassembler = Reassembler::new(1024);
        assert_eq!(
            reassembler.push(&peer(1), &parts[0], 0).unwrap(),
            Some(b"short".to_vec())
        );
        assert!(reassembler.request_missing(&msg_id).is_none());
    }

    #[test]
    fn rejects_fragment_from_a_different_peer_without_touching_pending() {
        let msg_id = id();
        let payload = vec![5u8; 300];
        let parts = fragment(msg_id, &payload, 100).unwrap();
        let mut reassembler = Reassembler::new(1 << 20);
        assert_eq!(reassembler.push(&peer(1), &parts[0], 0).unwrap(), None);
        assert_eq!(
            reassembler.push(&peer(2), &parts[1], 0).unwrap_err(),
            FragmentError::PeerMismatch
        );
        // The original peer can still finish its message.
        let mut result = None;
        for part in &parts[1..] {
            result = reassembler.push(&peer(1), part, 1).unwrap();
        }
        assert_eq!(result, Some(payload));
    }

    #[test]
    fn enforces_per_peer_and_global_message_quotas() {
        let mut limits = ReassemblyLimits::new(1 << 20);
        limits.max_messages_per_peer = 2;
        limits.max_messages = 3;
        let mut reassembler = Reassembler::with_limits(limits);
        assert_eq!(reassembler.push(&peer(1), &partial(1), 0).unwrap(), None);
        assert_eq!(reassembler.push(&peer(1), &partial(2), 0).unwrap(), None);
        assert_eq!(
            reassembler.push(&peer(1), &partial(3), 0).unwrap_err(),
            FragmentError::PeerQuotaExceeded
        );
        assert_eq!(reassembler.push(&peer(2), &partial(4), 0).unwrap(), None);
        assert_eq!(
            reassembler.push(&peer(3), &partial(5), 0).unwrap_err(),
            FragmentError::MessageQuotaExceeded
        );
        assert_eq!(reassembler.pending_count(), 3);
    }

    #[test]
    fn enforces_aggregate_metadata_cap() {
        let mut limits = ReassemblyLimits::new(1 << 20);
        limits.max_metadata_bytes = 16;
        let mut reassembler = Reassembler::with_limits(limits);
        assert_eq!(
            reassembler.push(&peer(1), &partial(1), 0).unwrap_err(),
            FragmentError::MetadataLimit
        );
        assert_eq!(reassembler.pending_count(), 0);
        assert_eq!(reassembler.buffered_bytes(), 0);
    }

    #[test]
    fn prune_reclaims_all_accounting() {
        let msg_id = PacketId::derive(b"fragment-prune", &[b"1"]);
        let parts = fragment(msg_id, &vec![1u8; 300], 100).unwrap();
        let mut reassembler = Reassembler::new(1 << 20);
        assert_eq!(reassembler.push(&peer(1), &parts[0], 10).unwrap(), None);
        assert!(reassembler.buffered_bytes() > 0);
        assert_eq!(reassembler.prune(100, 30), 1);
        assert_eq!(reassembler.buffered_bytes(), 0);
        assert_eq!(reassembler.pending_count(), 0);
    }
}
