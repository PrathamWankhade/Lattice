use mesh_protocol::bundle::{BundlePriority, BundleStatus};
use mesh_protocol::ids::{DestHint, PacketId};
use thiserror::Error;

/// One store-and-forward bundle. `raw_frame` is the complete outer frame; link
/// fragmentation happens at send time against the negotiated MTU.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredBundle {
    pub packet_id: PacketId,
    pub dest_hint: DestHint,
    /// Hint of the node that handed us this bundle, or our own hint when we
    /// composed it. `DestHint::broadcast()` means "unknown / sealed origin".
    pub source_hint: DestHint,
    pub packet_type: u8,
    pub ttl: u8,
    /// The hop budget the bundle started with, so the UI can show "3 / 7 hops".
    pub max_hops: u8,
    pub hop_count: u8,
    pub priority: u8,
    pub status: u8,
    /// True when a relay has formally accepted custody of this bundle.
    pub custody: bool,
    pub raw_frame: Vec<u8>,
    pub expires_at: u64,
    pub created_at: u64,
}

impl StoredBundle {
    pub fn priority_band(&self) -> BundlePriority {
        BundlePriority::from_code(self.priority)
    }

    pub fn lifecycle(&self) -> BundleStatus {
        BundleStatus::from_code(self.status)
    }

    pub fn size(&self) -> usize {
        self.raw_frame.len()
    }
}

/// What happened to a bundle on one link. Used for the accountability log and
/// for the "carried by N peers" UI state.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
#[repr(u8)]
pub enum TransmissionAction {
    Sent = 0,
    Received = 1,
    Dropped = 2,
    CustodyAccepted = 3,
}

impl TransmissionAction {
    pub const fn code(self) -> u8 {
        self as u8
    }

    pub fn from_code(code: u8) -> Self {
        match code {
            1 => Self::Received,
            2 => Self::Dropped,
            3 => Self::CustodyAccepted,
            _ => Self::Sent,
        }
    }

    pub const fn label(self) -> &'static str {
        match self {
            Self::Sent => "SENT",
            Self::Received => "RECEIVED",
            Self::Dropped => "DROPPED",
            Self::CustodyAccepted => "CUSTODY",
        }
    }
}

/// One append-only accountability record. `signature` is an Ed25519 signature by
/// the local device over the record fields, giving non-repudiation of handling
/// without putting a 64-byte trailer on every relayed frame.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TransmissionEntry {
    pub log_id: [u8; 16],
    pub packet_id: PacketId,
    pub peer_hint: DestHint,
    pub action: u8,
    pub timestamp: u64,
    pub signature: Vec<u8>,
}

/// A peer as seen by the routing/neighbor layer.
#[derive(Clone, Debug, PartialEq)]
pub struct NeighborRecord {
    pub peer_id: [u8; 32],
    pub dest_hint: DestHint,
    pub nickname: String,
    pub trust_level: i64,
    pub last_seen_at: u64,
    pub last_rssi: i32,
    pub encounter_count: u32,
    /// PRoPHET-style delivery predictability in `[0.0, 1.0]`.
    pub delivery_predictability: f32,
}

/// One locally persisted conversation message. The body is plaintext and lives
/// only inside the encrypted database; the relay bundle stays sealed.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MessageRecord {
    pub msg_id: [u8; 16],
    pub conv_id: [u8; 16],
    pub sender_id: [u8; 32],
    pub peer_id: [u8; 32],
    pub body: String,
    pub created_at: u64,
}

/// One durable mutation inside an authenticated-delivery transaction.
///
/// [`StoreOp::InsertBundle`] and [`StoreOp::MarkSeen`] are conflict gates: if
/// either finds an existing row the whole batch is rolled back and
/// [`BundleStore::apply_atomic`] reports `false`. Every other operation is
/// idempotent (or updates only if the row exists) so a retried transaction is
/// safe. A storage error rolls the entire batch back and is returned to the
/// caller instead of being swallowed.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum StoreOp {
    /// Insert a bundle, treating an existing packet ID as a duplicate conflict.
    InsertBundle(StoredBundle),
    /// Insert a bundle if absent without failing on an existing row.
    StoreBundle(StoredBundle),
    /// Commit an authenticated or locally originated packet ID. Existing ID is
    /// a duplicate conflict.
    MarkSeen {
        packet_id: PacketId,
        now: u64,
    },
    SetStatus {
        packet_id: PacketId,
        status: u8,
    },
    SetCustody {
        packet_id: PacketId,
        custody: bool,
    },
    LogTransmission(TransmissionEntry),
    InsertMessage(MessageRecord),
    /// Mark an outgoing message as acknowledged by its recipient.
    ConfirmMessage([u8; 16]),
}

#[derive(Debug, Error)]
pub enum StoreError {
    #[error("sqlite: {0}")]
    Sqlite(#[from] rusqlite::Error),
    /// The database could not be opened with the supplied key. This is
    /// deliberately coarse: SQLite/SQLCipher report wrong keys, plaintext
    /// files and corrupt headers with the same "not a database" error.
    #[error("database key rejected or file is not an encrypted Lattice database")]
    InvalidKey,
    #[error("io: {0}")]
    Io(#[from] std::io::Error),
    #[error("{0}")]
    Other(String),
}

/// Backend contract shared by the simulator and the on-device store.
pub trait BundleStore: Send {
    /// Returns `true` when the bundle was newly inserted.
    fn insert(&mut self, bundle: StoredBundle) -> Result<bool, StoreError>;
    fn contains(&self, id: &PacketId) -> bool;
    fn get(&self, id: &PacketId) -> Option<StoredBundle>;
    fn len(&self) -> usize;
    fn is_empty(&self) -> bool {
        self.len() == 0
    }
    fn bytes(&self) -> usize;
    fn ids(&self) -> Vec<PacketId>;

    /// Update the lifecycle status of a stored bundle.
    fn set_status(&mut self, id: &PacketId, status: u8) -> bool;

    /// Mark whether a relay has formally accepted custody.
    fn set_custody(&mut self, id: &PacketId, custody: bool) -> bool;

    /// Number of bundles currently held under formal custody.
    fn custody_count(&self) -> usize;

    /// Distinct peers this device has exchanged one bundle with. This is the
    /// local knowledge behind the "carried by N peers" UI state: it counts
    /// every link that has sent, received or accepted custody, and ignores
    /// failed offers so a dropped frame never inflates the replica count.
    fn carrier_count(&self, id: &PacketId) -> usize;

    /// Bytes currently queued for one destination hint.
    fn bytes_for_dest(&self, dest: &DestHint) -> usize;

    /// Every authenticated or locally originated ID this node has committed.
    /// Sync summaries advertise this set, not stored or relayed bundles:
    /// relays cannot authenticate sealed payloads, so durable seen IDs are
    /// only written once the destination has authenticated a frame (or the
    /// local node originated it).
    fn seen_ids(&self) -> Vec<PacketId>;

    /// Bundles still live at `now`, highest priority first, oldest first.
    fn due(&self, now: u64, limit: usize) -> Vec<StoredBundle>;

    /// Bundles still live at `now`, newest first. Used to guarantee that fresh
    /// traffic is not starved behind an older relay backlog.
    fn newest(&self, now: u64, limit: usize) -> Vec<StoredBundle>;
    fn remove(&mut self, id: &PacketId) -> bool;
    fn prune_expired(&mut self, now: u64) -> usize;

    /// Drop up to `limit` bundles, lowest priority, most-relayed and oldest
    /// first. High hop counts are already widely distributed, so they are the
    /// cheapest copies to lose.
    fn evict_lowest(&mut self, limit: usize) -> usize;

    /// Drop the least valuable bundles queued for one destination until it is
    /// back under its per-peer quota.
    fn evict_dest_lowest(&mut self, dest: &DestHint, limit: usize) -> usize;

    /// Returns `true` if the packet had not been seen before.
    fn mark_seen(&mut self, id: &PacketId, now: u64) -> bool;
    fn seen_count(&self) -> usize;
    fn prune_seen(&mut self, before: u64) -> usize;

    /// Append an accountability record. Returns `false` if the log id already
    /// exists, which makes retries idempotent.
    fn log_transmission(&mut self, entry: &TransmissionEntry) -> Result<bool, StoreError>;
    fn transmission_logs(&self, limit: usize) -> Vec<TransmissionEntry>;

    /// Record a radio encounter and update PRoPHET delivery predictability.
    /// Returns the new predictability for the peer.
    fn record_encounter(
        &mut self,
        peer_id: &[u8; 32],
        dest_hint: &[u8; 8],
        rssi: i32,
        now: u64,
    ) -> Result<f32, StoreError>;

    /// Atomically apply a batch of durable mutations.
    ///
    /// Returns `Ok(true)` when the whole batch committed, `Ok(false)` when a
    /// conflict gate (`InsertBundle` or `MarkSeen`) found an existing row (in
    /// which case nothing in the batch is applied), and `Err` on storage
    /// failure (again with the whole batch rolled back). The SQLite backend
    /// wraps the batch in one transaction, so a crash before commit leaves no
    /// partial delivery, receipt, message or accountability record behind.
    fn apply_atomic(&mut self, ops: &[StoreOp]) -> Result<bool, StoreError>;

    fn neighbors(&self) -> Vec<NeighborRecord>;
}
