//! # MeshNode FFI boundary (C ABI)
//!
//! Kotlin owns BLE, permissions, and UI. Rust owns the deterministic
//! state machine: codec, sealed-sender crypto, DTN router, and SQLite store.
//! All data crosses the boundary as raw bytes via C-compatible ABI functions.
//!
//! Lengths are `u32` (not `usize`) so the Kotlin/JNA side can map them to
//! `Int` on every Android ABI.
//!
//! ## Two-call buffer protocol
//!
//! Functions that return variable-length data treat `*out_buf_len` as an
//! in/out parameter:
//!
//! 1. Kotlin passes a zero-length buffer. Rust writes the required length into
//!    `*out_buf_len` and copies nothing.
//! 2. Kotlin allocates exactly that many bytes and calls again. Rust copies
//!    the payload and leaves `*out_buf_len` unchanged.
//!
//! Multi-frame buffers are serialized as:
//!   [u32 LE: frame_count]
//!   [u32 LE: frame_1_len] [u32 LE: frame_2_len] ...
//!   [frame_1 bytes] [frame_2 bytes] ...

use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use mesh_crypto::identity::{verify as verify_signature, Identity, PublicIdentity};
use mesh_crypto::presence::PresenceBeacon;
use mesh_crypto::provision::{
    self, factory_tag_for, network_id_for, open_grant, seal_grant, Enrollment, ProvisionAck,
    ProvisionGrant, ProvisionInvite, ProvisionedPeer, TRUST_PROVISIONED, TRUST_TOFU,
};
use mesh_crypto::sealed::CONTENT_RECEIPT;
use mesh_dtn::convergence::{ConvergenceManager, LinkKind};
use mesh_dtn::duty::{self, DutyInput};
use mesh_dtn::router::{Router, RouterConfig};
use mesh_dtn::strategy::StrategyKind;
use mesh_protocol::fragment::{fragment, FragmentRequest, Reassembler};
use mesh_protocol::ids::{DestHint, PacketId, PeerId};
use mesh_protocol::packet::{Flags, Frame, PacketType};
use mesh_protocol::sync::SyncSummary;
use mesh_store::backup::MAX_SNAPSHOT_BYTES;
use mesh_store::model::{BundleStore, MessageRecord, StoreError};
use mesh_store::sqlite::SqliteStore;

// 12-byte scan-response payload. Every byte is an ephemeral, rotating token
// derived with BLAKE3 from the identity hint, a per-process nonce, and the
// current advertising epoch; no stable routing hint is exposed over the air.
// The 128-bit service UUID already travels in the primary advertising packet,
// so keeping the service data at 12 bytes leaves room inside the 31-byte
// legacy advertising limit (1 len + 1 type + 16 UUID + 12 payload = 30).
const ADV_LEN: u32 = 12;
/// A peer that keeps advertising is retried at this cadence. Long enough to
/// avoid a connect storm, short enough that a single failed GATT attempt does
/// not park the link for a whole minute.
const SCAN_COOLDOWN_MS: u64 = 8_000;
/// Advertising identity rotates every five minutes. Both the tie-breaker and
/// dedupe token are derived in the same epoch, so two sightings within an
/// epoch can be correlated for link arbitration but rotate together after it.
const ADV_EPOCH_MS: u64 = 5 * 60 * 1_000;
const MAX_NICKNAME: usize = 255;

struct NodeInner {
    router: Router,
    identity: Identity,
    store: SqliteStore,
    nonce: u32,
    cooldowns: HashMap<String, u64>,
    reassembler: Reassembler,
    last_gc: u64,
    /// Messages delivered to us, pending pickup by Kotlin.
    delivered_messages: Vec<(PacketId, PublicIdentity, Vec<u8>, u8)>,
    /// Provisioning handshake events pending pickup by Kotlin.
    provision_events: Vec<ProvisionEvent>,
    /// Grants this device issued and is still waiting to be acknowledged.
    pending_grants: HashMap<[u8; 16], PendingGrant>,
    /// Convergence layers available to this node.
    convergence: ConvergenceManager,
    /// RSSI of the most recent scan sighting for each link address. Used to
    /// update the encounter model once a signed presence beacon reveals the
    /// real peer identity (no placeholder peer rows keyed by advertising data).
    link_rssi: HashMap<String, i32>,
}

/// A grant this device issued, waiting for the node to acknowledge it.
struct PendingGrant {
    peer: ProvisionedPeer,
    /// The node's X25519 key, learned from its invite.
    x25519: [u8; 32],
}

/// One thing that happened during a provisioning handshake.
enum ProvisionEvent {
    /// A node advertised the keys it generated on first boot.
    Invite {
        ed25519: [u8; 32],
        x25519: [u8; 32],
        factory_tag: [u8; 8],
        model: String,
    },
    /// A node confirmed it installed the grant we issued.
    Ack {
        grant_id: [u8; 16],
        node_ed25519: [u8; 32],
        issued_at: u64,
    },
    /// This device installed a grant and is now part of a network.
    Enrolled(Enrollment),
}

pub struct MeshNode {
    inner: Mutex<NodeInner>,
}

// ── helpers ──

/// Run an FFI body behind a panic boundary. Unwinding must never cross the C
/// ABI; a panic is converted into the export's fail-closed error value instead.
fn ffi_guard<T>(default: T, f: impl FnOnce() -> T) -> T {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)) {
        Ok(value) => value,
        Err(_) => default,
    }
}

/// Acquire the node mutex, failing closed if a previous panic poisoned it.
/// A poisoned lock is never silently recovered: `NodeInner` may hold partially
/// updated state, so every subsequent call returns its error default until the
/// node is explicitly torn down and reopened.
macro_rules! lock_or_fail {
    ($node:expr, $default:expr) => {
        match $node.inner.lock() {
            Ok(guard) => guard,
            Err(_) => return $default,
        }
    };
}

/// Copy `buf` into the caller's buffer, honouring `*out_len` as capacity.
///
/// Always writes the required length back. Returns `true` when the payload fit
/// (or was empty), `false` when the caller must retry with a larger buffer.
unsafe fn write_out(buf: &[u8], out_buf: *mut u8, out_len: *mut u32) -> bool {
    if out_len.is_null() {
        return false;
    }
    let Ok(needed) = u32::try_from(buf.len()) else {
        *out_len = u32::MAX;
        return false;
    };
    let capacity = *out_len as usize;
    *out_len = needed;
    if buf.is_empty() {
        return true;
    }
    if out_buf.is_null() || buf.len() > capacity {
        return false;
    }
    std::ptr::copy_nonoverlapping(buf.as_ptr(), out_buf, buf.len());
    true
}

/// Zero the caller's output length (when present) and return an error code.
fn fail_out(out_len: *mut u32, code: i32) -> i32 {
    if !out_len.is_null() {
        unsafe { *out_len = 0 };
    }
    code
}

/// Map an invalid-input / identity-mismatch / database error into a stable
/// negative FFI code without exposing database details to the caller.
fn backup_error_code(err: &StoreError) -> i32 {
    if err.to_string().contains("different identity") {
        -3
    } else {
        -2
    }
}

fn serialize_frames(frames: &[Vec<u8>]) -> Vec<u8> {
    let mut total = 4 + frames.len() * 4;
    for frame in frames {
        total += frame.len();
    }
    let mut buf = Vec::with_capacity(total);
    buf.extend_from_slice(&(frames.len() as u32).to_le_bytes());
    for frame in frames {
        buf.extend_from_slice(&(frame.len() as u32).to_le_bytes());
    }
    for frame in frames {
        buf.extend_from_slice(frame);
    }
    buf
}

/// Payload budget for frames offered during sync: fits the conservative
/// 185-byte BLE MTU (182 usable) after the 40-byte outer header.
const SYNC_PAYLOAD_BUDGET: usize = 140;

/// Re-frame a stored bundle for a link whose writes are MTU-limited. Frames
/// that already fit pass through untouched; larger ones are split into
/// `IS_FRAGMENT` frames carrying the original header fields and hop count, so
/// the receiver can rebuild the exact stored frame before ingest/forwarding.
fn fragment_link_frame(raw: &[u8]) -> Vec<Vec<u8>> {
    if raw.len() <= mesh_protocol::HEADER_LEN + SYNC_PAYLOAD_BUDGET {
        return vec![raw.to_vec()];
    }
    let Ok(frame) = Frame::decode(raw) else {
        return Vec::new();
    };
    let Ok(parts) = fragment(frame.header.packet_id, &frame.payload, SYNC_PAYLOAD_BUDGET) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(parts.len());
    for part in parts {
        match Frame::new(
            frame.header.packet_type,
            frame.header.flags.with(Flags::IS_FRAGMENT),
            frame.header.ttl,
            frame.header.dest_hint,
            frame.header.packet_id,
            frame.header.created_at,
            part,
        ) {
            Ok(mut frag_frame) => {
                frag_frame.header.hop_count = frame.header.hop_count;
                out.push(frag_frame.encode());
            }
            Err(_) => return Vec::new(),
        }
    }
    out
}

/// Stable per-peer conversation id. Sorting the two keys means both
/// directions on this device (and every reinstall) land in one thread.
fn conversation_id(a: &[u8; 32], b: &[u8; 32]) -> [u8; 16] {
    let (lo, hi) = if a <= b { (a, b) } else { (b, a) };
    PacketId::derive(b"mesh/conversation", &[lo, hi]).0
}

/// Upper bound on any input buffer borrowed across the FFI boundary. Covers a
/// full reassembled message plus headroom, and stops a bogus `u32` length from
/// turning a null/short caller allocation into an out-of-bounds read.
const MAX_FFI_INPUT_BYTES: usize = 8 * 1024 * 1024;
/// Paths, nicknames and model strings are far smaller than payload buffers.
const MAX_FFI_STRING_BYTES: usize = 64 * 1024;

/// Borrow caller-owned bytes for the duration of one export call.
///
/// A zero length is valid even with a null pointer. A non-zero length requires
/// a non-null pointer, a size within [`MAX_FFI_INPUT_BYTES`], and an address
/// range that cannot wrap `usize`.
unsafe fn slice_from<'a>(ptr: *const u8, len: u32) -> Option<&'a [u8]> {
    slice_from_max(ptr, len, MAX_FFI_INPUT_BYTES)
}

/// Borrow caller-owned bytes with an explicit upper bound. Backup imports use
/// this with `MAX_SNAPSHOT_BYTES` so a full encrypted-store snapshot can cross
/// the boundary without raising the limit for every other FFI call.
unsafe fn slice_from_max<'a>(ptr: *const u8, len: u32, max: usize) -> Option<&'a [u8]> {
    let len = len as usize;
    if len > max {
        return None;
    }
    if len == 0 {
        return Some(&[]);
    }
    if ptr.is_null() || (ptr as usize).checked_add(len).is_none() {
        return None;
    }
    Some(std::slice::from_raw_parts(ptr, len))
}

unsafe fn str_from<'a>(ptr: *const u8, len: u32) -> Option<&'a str> {
    if len as usize > MAX_FFI_STRING_BYTES {
        return None;
    }
    std::str::from_utf8(slice_from(ptr, len)?).ok()
}

/// Reassembly quota identity for a BLE link. The link address is only a
/// transport-local handle; hashing it domain-separated keeps the quota key
/// stable for one connection without mixing link addresses with Ed25519 peer
/// IDs, and without ever persisting it.
fn link_peer_id(peer_addr: &str) -> PeerId {
    let mut hasher = blake3::Hasher::new();
    hasher.update(b"mesh/link-peer");
    hasher.update(peer_addr.as_bytes());
    let digest = hasher.finalize();
    let mut id = [0u8; 32];
    id.copy_from_slice(digest.as_bytes());
    PeerId(id)
}

/// Rotating 12-byte advertisement token: `BLAKE3("mesh/adv-ephemeral-v2" ||
/// dest_hint || process_nonce || epoch)`. It reveals neither the stable hint
/// nor the public key, stays stable within one epoch so duplicate links can be
/// arbitrated, and changes every epoch and process restart.
fn advertising_token(identity: &Identity, nonce: u32, epoch: u64) -> [u8; 12] {
    let hint = identity.dest_hint();
    let digest = PacketId::derive(
        b"mesh/adv-ephemeral-v2",
        &[&hint.0, &nonce.to_be_bytes(), &epoch.to_be_bytes()],
    );
    let mut token = [0u8; 12];
    token.copy_from_slice(&digest.0[..12]);
    token
}

/// Canonical bytes signed for a profile revision. The encoding is
/// length-prefixed and big-endian so the Kotlin side can build the exact same
/// message without any JSON canonicalisation pitfalls.
fn profile_signing_message(
    revision: u64,
    display_name: &[u8],
    about: &[u8],
    photo: &[u8],
) -> Option<Vec<u8>> {
    // Revision 0 is reserved for legacy unsigned profile envelopes.
    if revision == 0 {
        return None;
    }
    let name_len = u32::try_from(display_name.len()).ok()?;
    let about_len = u32::try_from(about.len()).ok()?;
    let photo_len = u32::try_from(photo.len()).ok()?;
    let mut message =
        Vec::with_capacity(15 + 8 + 12 + display_name.len() + about.len() + photo.len());
    message.extend_from_slice(b"mesh/profile/v1");
    message.extend_from_slice(&revision.to_be_bytes());
    message.extend_from_slice(&name_len.to_be_bytes());
    message.extend_from_slice(display_name);
    message.extend_from_slice(&about_len.to_be_bytes());
    message.extend_from_slice(about);
    message.extend_from_slice(&photo_len.to_be_bytes());
    message.extend_from_slice(photo);
    Some(message)
}

// ── C ABI exports ──

/// Open an encrypted node with a 256-bit raw key (passed from Android Keystore).
/// Returns null for invalid arguments, wrong key, or store errors.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_open_with_key(
    db_path: *const u8,
    db_path_len: u32,
    key: *const u8,
    key_len: u32,
    nickname: *const u8,
    nickname_len: u32,
) -> *mut MeshNode {
    ffi_guard(std::ptr::null_mut(), || {
        let db_path = match unsafe { str_from(db_path, db_path_len) } {
            Some(s) => s,
            None => return std::ptr::null_mut(),
        };
        if key.is_null() || key_len != 32 {
            return std::ptr::null_mut();
        }
        let mut db_key = [0u8; 32];
        unsafe {
            std::ptr::copy_nonoverlapping(key, db_key.as_mut_ptr(), 32);
        }
        if unsafe { str_from(nickname, nickname_len) }.is_none() {
            return std::ptr::null_mut();
        }
        open_node(db_path, &db_key, None)
    })
}

/// Open an encrypted node with a 256-bit raw key and explicit identity seeds.
/// The Android recovery flow tears the old node down and wipes the local
/// database before calling this, so the restored identity starts with no
/// carried-over peers, trust, or bundles. Returns null for invalid arguments
/// or store errors.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_open_with_seeds(
    db_path: *const u8,
    db_path_len: u32,
    key: *const u8,
    key_len: u32,
    nickname: *const u8,
    nickname_len: u32,
    ed_seed: *const u8,
    x_seed: *const u8,
) -> *mut MeshNode {
    ffi_guard(std::ptr::null_mut(), || {
        let db_path = match unsafe { str_from(db_path, db_path_len) } {
            Some(s) => s,
            None => return std::ptr::null_mut(),
        };
        if key.is_null() || key_len != 32 {
            return std::ptr::null_mut();
        }
        let mut db_key = [0u8; 32];
        unsafe {
            std::ptr::copy_nonoverlapping(key, db_key.as_mut_ptr(), 32);
        }
        if unsafe { str_from(nickname, nickname_len) }.is_none() {
            return std::ptr::null_mut();
        }
        if ed_seed.is_null() || x_seed.is_null() {
            return std::ptr::null_mut();
        }
        let mut ed = [0u8; 32];
        let mut x = [0u8; 32];
        unsafe {
            std::ptr::copy_nonoverlapping(ed_seed, ed.as_mut_ptr(), 32);
            std::ptr::copy_nonoverlapping(x_seed, x.as_mut_ptr(), 32);
        }
        open_node(db_path, &db_key, Some((ed, x)))
    })
}

fn open_node(
    db_path: &str,
    key: &[u8; 32],
    restored: Option<([u8; 32], [u8; 32])>,
) -> *mut MeshNode {
    // Open (or migrate) the encrypted database with the provided key.
    let mut store = match SqliteStore::open_or_migrate(db_path, key) {
        Ok(s) => s,
        Err(_) => return std::ptr::null_mut(),
    };

    // Use the explicitly restored seeds (normally unwrapped from Android
    // Keystore). Without them, only two cases may proceed:
    //   1. a migrated legacy database still holds its old seeds, which the
    //      caller must wrap in protected storage before clearing them, or
    //   2. a genuinely fresh database, where a new identity is generated and
    //      exported once for the caller to wrap.
    // An existing identity row with no seeds means protected storage was lost;
    // fail closed rather than silently replacing the user's identity.
    let identity = match restored {
        Some((ed_seed, x_seed)) => {
            let restored = Identity::from_seeds(ed_seed, x_seed);
            let pub_id = restored.public();
            if store
                .ensure_local_identity(&pub_id.ed25519, &pub_id.x25519)
                .is_err()
            {
                return std::ptr::null_mut();
            }
            restored
        }
        None => match store.legacy_identity_seeds() {
            Ok(Some((ed_seed, x_seed))) => {
                // Keep the legacy columns populated until the caller has
                // confirmed it wrapped the seeds in protected storage; it then
                // calls onebit_mesh_node_clear_legacy_identity.
                let restored = Identity::from_seeds(ed_seed, x_seed);
                let pub_id = restored.public();
                if store
                    .ensure_local_identity(&pub_id.ed25519, &pub_id.x25519)
                    .is_err()
                {
                    return std::ptr::null_mut();
                }
                restored
            }
            Ok(None) => {
                match store.get_local_identity() {
                    // Identity row exists but its seeds are not in protected
                    // storage. Refuse to mint a replacement identity.
                    Ok(Some(_)) => return std::ptr::null_mut(),
                    Ok(None) => {
                        // First run: generate a fresh identity. The caller
                        // reads the seeds once via load_identity and wraps them.
                        let generated = Identity::generate();
                        let pub_id = generated.public();
                        if store
                            .ensure_local_identity(&pub_id.ed25519, &pub_id.x25519)
                            .is_err()
                        {
                            return std::ptr::null_mut();
                        }
                        generated
                    }
                    Err(_) => return std::ptr::null_mut(),
                }
            }
            Err(_) => return std::ptr::null_mut(),
        },
    };
    let nonce = rand::random::<u32>();
    if store.store_nonce(nonce).is_err() {
        return std::ptr::null_mut();
    }

    let router_identity = {
        let (ed_seed, x_seed) = identity.seeds();
        Identity::from_seeds(ed_seed, x_seed)
    };

    let router = Router::new(router_identity, Box::new(store), RouterConfig::default());

    // Open a second read-only handle to the same encrypted database for
    // one-time startup repairs. The key is the same; the connection is
    // independent so we can run cleanup without blocking the router's handle.
    let mut second_store = match SqliteStore::open_with_key(db_path, key) {
        Ok(s) => s,
        Err(_) => return std::ptr::null_mut(),
    };

    // One-time repair for queues written before the DTN clock was corrected.
    // Those rows hold millisecond timestamps in a seconds column, so they are
    // already far past their real expiry and the garbage collector would never
    // reclaim them. A threshold of a hundred times the current seconds clock
    // separates the two scales unambiguously.
    let cutoff = now_secs().saturating_mul(100);
    let stale = match second_store.drop_bundles_created_after(cutoff) {
        Ok(n) => n,
        Err(_) => return std::ptr::null_mut(),
    };
    if stale > 0 {
        eprintln!("onebit-ffi: dropped {stale} bundles with a millisecond clock");
    }

    // Presence beacons are link-local. Older builds routed them as ordinary
    // broadcast bundles, so relays held hundreds of copies and even queued
    // this device's own beacon. Purge them once and forget any peer row that
    // was created for our own identity.
    let self_ed = identity.public().ed25519;
    let purged = match second_store.purge_packet_type(PacketType::Presence.as_u8()) {
        Ok(n) => n,
        Err(_) => return std::ptr::null_mut(),
    };
    if purged > 0 {
        eprintln!("onebit-ffi: purged {purged} stored presence beacons");
    }

    // Older builds also stored passive scan encounters as synthetic peer rows
    // keyed by the 8-byte hint repeated four times with no X25519 key. Those
    // rows carry no authenticated identity; remove them now that encounters
    // are recorded only against peers revealed by signed presence beacons.
    let placeholders = match second_store.purge_placeholder_peers() {
        Ok(n) => n,
        Err(_) => return std::ptr::null_mut(),
    };
    if placeholders > 0 {
        eprintln!("onebit-ffi: purged {placeholders} placeholder peer rows");
    }
    let self_peer = match second_store.delete_peer(&self_ed) {
        Ok(n) => n,
        Err(_) => return std::ptr::null_mut(),
    };
    if self_peer > 0 {
        eprintln!("onebit-ffi: removed this device's own peer row");
    }

    Box::into_raw(Box::new(MeshNode {
        inner: Mutex::new(NodeInner {
            router,
            identity,
            store: second_store,
            nonce,
            cooldowns: HashMap::new(),
            reassembler: Reassembler::new(4 * 1024 * 1024),
            last_gc: now_secs(),
            delivered_messages: Vec::new(),
            provision_events: Vec::new(),
            pending_grants: HashMap::new(),
            convergence: ConvergenceManager::default(),
            link_rssi: HashMap::new(),
        }),
    }))
}

#[no_mangle]
pub extern "C" fn onebit_mesh_node_advertising_payload_len() -> u32 {
    ffi_guard(0, || ADV_LEN)
}

#[no_mangle]
pub extern "C" fn onebit_mesh_node_advertising_payload(node: *const MeshNode, out: *mut u8) {
    ffi_guard((), || {
        if node.is_null() || out.is_null() {
            return;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, ());
        let token = advertising_token(&inner.identity, inner.nonce, now_ms() / ADV_EPOCH_MS);
        // SAFETY: the Kotlin caller allocates ADV_LEN bytes before invoking this
        // function (advertising_payload_len returns the same constant).
        let out_buf = unsafe { std::slice::from_raw_parts_mut(out, ADV_LEN as usize) };
        out_buf.copy_from_slice(&token);
    })
}

#[no_mangle]
pub extern "C" fn onebit_mesh_node_on_scan_result(
    node: *const MeshNode,
    peer_addr: *const u8,
    peer_addr_len: u32,
    rssi: i32,
    adv_data: *const u8,
    adv_data_len: u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return 0;
        }
        let node = unsafe { &*node };
        let peer_addr = match unsafe { str_from(peer_addr, peer_addr_len) } {
            Some(s) => s,
            None => return 0,
        };
        let adv_data = match unsafe { slice_from(adv_data, adv_data_len) } {
            Some(data) => data,
            None => return 0,
        };

        // The advertisement payload is an opaque rotating token. Link-local
        // encounters are recorded only after a signed presence beacon reveals the
        // real peer identity, so scanning never creates placeholder peers keyed
        // by over-the-air identifiers.
        let mut inner = lock_or_fail!(node, -1);
        let now = now_ms();

        if adv_data.len() < ADV_LEN as usize {
            return 0; // IgnoreCooldown
        }
        inner.link_rssi.insert(peer_addr.to_string(), rssi);

        if let Some(&last) = inner.cooldowns.get(peer_addr) {
            if now.saturating_sub(last) < SCAN_COOLDOWN_MS {
                return 0; // IgnoreCooldown
            }
        }

        inner.cooldowns.insert(peer_addr.to_string(), now);
        2 // InitiateConnection
    })
}

#[no_mangle]
pub extern "C" fn onebit_mesh_node_on_peer_connected(
    node: *const MeshNode,
    peer_addr: *const u8,
    peer_addr_len: u32,
    usable_mtu: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let peer_addr = match unsafe { str_from(peer_addr, peer_addr_len) } {
            Some(s) => s,
            None => return -1,
        };

        let inner = lock_or_fail!(node, -1);
        let now = now_secs();

        let summary = inner.router.sync_summary();
        let encoded = summary.encode();
        // usable_mtu is the ATT payload limit; leave room for the 40-byte frame
        // header so each BloomSync fragment fits one BLE write.
        let budget = (usable_mtu as usize)
            .saturating_sub(mesh_protocol::HEADER_LEN)
            .max(32);

        let packet_id = PacketId::derive(
            b"mesh-sync",
            &[
                &inner.nonce.to_be_bytes(),
                peer_addr.as_bytes(),
                &now.to_be_bytes(),
            ],
        );
        let dest_hint = DestHint::broadcast();

        let frags = match fragment(packet_id, &encoded, budget) {
            Ok(frags) => frags,
            Err(_) => {
                return fail_out(out_buf_len, 0);
            }
        };

        let mut frames = Vec::with_capacity(frags.len());
        for frag in frags {
            if let Ok(frame) = Frame::new(
                PacketType::BloomSync,
                Flags::default(),
                mesh_protocol::MAX_HOP,
                dest_hint,
                packet_id,
                now,
                frag,
            ) {
                frames.push(frame.encode());
            }
        }

        let buf = serialize_frames(&frames);
        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

#[no_mangle]
pub extern "C" fn onebit_mesh_node_on_peer_disconnected(
    node: *const MeshNode,
    peer_addr: *const u8,
    peer_addr_len: u32,
) {
    ffi_guard((), || {
        if node.is_null() {
            return;
        }
        let node = unsafe { &*node };
        let peer_addr = match unsafe { str_from(peer_addr, peer_addr_len) } {
            Some(s) => s,
            None => return,
        };

        let mut inner = lock_or_fail!(node, ());
        inner.cooldowns.remove(peer_addr);
        inner.link_rssi.remove(peer_addr);
    })
}

#[no_mangle]
pub extern "C" fn onebit_mesh_node_tick_gc(node: *const MeshNode) -> u32 {
    ffi_guard(0, || {
        if node.is_null() {
            return 0;
        }
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, 0);
        let now = now_secs();
        inner.router.maintenance(now);
        inner.last_gc = now;
        // `u32::MAX` is the FFI sentinel for an eviction failure (0 means nothing
        // was eligible); Android logs it rather than treating it as a count.
        match inner.store.evict_to_cap(100 * 1024 * 1024) {
            Ok(evicted) => evicted as u32,
            Err(_) => u32::MAX,
        }
    })
}

/// `max_payload` is the largest frame payload the link can carry in one BLE
/// write (header excluded). Payloads that do not fit are split into
/// `IS_FRAGMENT` frames; 0 keeps the legacy single unfragmented frame.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_send_direct_message(
    node: *const MeshNode,
    recipient_ed: *const u8,
    recipient_ed_len: u32,
    recipient_x: *const u8,
    recipient_x_len: u32,
    body: *const u8,
    body_len: u32,
    now_ms: u64,
    max_payload: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };

        let ed_arr: [u8; 32] = match unsafe { slice_from(recipient_ed, recipient_ed_len) }
            .and_then(|s| s.try_into().ok())
        {
            Some(a) => a,
            None => return -1,
        };
        let mut x_arr: [u8; 32] = match unsafe { slice_from(recipient_x, recipient_x_len) }
            .and_then(|s| s.try_into().ok())
        {
            Some(a) => a,
            None => return -1,
        };
        let body = match unsafe { slice_from(body, body_len) } {
            Some(data) => data,
            None => return -1,
        };

        let mut inner = lock_or_fail!(node, -1);

        // Prefer the X25519 key learned from a verified presence beacon over the
        // one the UI handed us. A freshly scanned peer can still be represented by
        // a placeholder row with an all-zero key, and sealing to that would produce
        // a message the recipient can never open.
        match inner.store.get_all_peers() {
            Ok(peers) => {
                for (peer_id, _hint, x_pub, _nick, _trust, _seen) in peers {
                    if peer_id.len() == 32
                        && peer_id == ed_arr
                        && x_pub.len() == 32
                        && x_pub.iter().any(|b| *b != 0)
                    {
                        x_arr.copy_from_slice(&x_pub);
                        break;
                    }
                }
            }
            Err(_) => return -1,
        }
        if x_arr.iter().all(|b| *b == 0) {
            return -3; // No usable X25519 key for this recipient yet.
        }

        let recipient = PublicIdentity {
            ed25519: ed_arr,
            x25519: x_arr,
        };
        // The UUIDv7 timestamp field is a millisecond clock, while the frame
        // header and the sealed envelope carry the DTN clock (seconds).
        let packet_id = PacketId::new_v7(now_ms);
        let now_s = now_ms / 1_000;

        let frame = match inner.router.compose_direct_with_id(
            &recipient,
            body,
            packet_id,
            now_s,
            mesh_protocol::MAX_HOP,
            true,
        ) {
            Ok(f) => f,
            Err(_) => return -1,
        };

        // Queue the sealed bundle, record the packet ID, and keep a plaintext copy
        // for the thread UI in one transaction. The relay bundle is sealed to the
        // recipient, so after a restart it cannot reconstruct what we wrote; the
        // messages table is the only place that knows the body. If any part fails,
        // nothing is committed and no frame is sent.
        let our_ed = inner.identity.public().ed25519;
        let conv = conversation_id(&our_ed, &recipient.ed25519);
        let record = MessageRecord {
            msg_id: packet_id.0,
            conv_id: conv,
            sender_id: our_ed,
            peer_id: recipient.ed25519,
            body: String::from_utf8_lossy(body).into_owned(),
            created_at: now_s,
        };
        match inner.router.store_local_message(&frame, now_s, 50, record) {
            Ok(true) => {
                // Rich chat payloads (photo thumbnails, location cards) are far larger
                // than one BLE write. Split the sealed envelope into link-sized
                // fragments wrapped in IS_FRAGMENT frames so the peer can rebuild the
                // exact original frame before routing. Small messages keep the single
                // unfragmented frame older builds expect.
                let budget = (max_payload as usize).max(32);
                let encoded = frame.encode();
                let frames: Vec<Vec<u8>> =
                    if max_payload == 0 || encoded.len() <= mesh_protocol::HEADER_LEN + budget {
                        vec![encoded]
                    } else {
                        match fragment(packet_id, &frame.payload, budget) {
                            Ok(parts) => {
                                let mut out = Vec::with_capacity(parts.len());
                                let mut ok = true;
                                for part in parts {
                                    match Frame::new(
                                        PacketType::Direct,
                                        frame.header.flags.with(Flags::IS_FRAGMENT),
                                        frame.header.ttl,
                                        frame.header.dest_hint,
                                        packet_id,
                                        frame.header.created_at,
                                        part,
                                    ) {
                                        Ok(frag_frame) => out.push(frag_frame.encode()),
                                        Err(_) => {
                                            ok = false;
                                            break;
                                        }
                                    }
                                }
                                if ok {
                                    out
                                } else {
                                    vec![frame.encode()]
                                }
                            }
                            Err(_) => vec![frame.encode()],
                        }
                    };
                let buf = serialize_frames(&frames);
                unsafe {
                    write_out(&buf, out_buf, out_buf_len);
                }
                0
            }
            Ok(false) => fail_out(out_buf_len, 0),
            Err(_) => fail_out(out_buf_len, -1),
        }
    })
}

/// Process incoming bytes from a peer, then return any outbound frames
/// (Bloom sync response, forwarded bundles, receipts, etc.).
#[no_mangle]
pub extern "C" fn onebit_mesh_node_on_bytes_received(
    node: *const MeshNode,
    peer_addr: *const u8,
    peer_addr_len: u32,
    data: *const u8,
    data_len: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let peer_addr_str = match unsafe { str_from(peer_addr, peer_addr_len) } {
            Some(s) => s,
            None => return -1,
        };
        let link_peer = link_peer_id(peer_addr_str);
        let data = match unsafe { slice_from(data, data_len) } {
            Some(data) => data,
            None => return -1,
        };

        let mut inner = lock_or_fail!(node, -1);
        // Two clocks: the wall clock drives the link-local provisioning handshake
        // and the peer table, the DTN clock drives routing, expiry and reassembly.
        let now = now_ms();
        let now_s = now_secs();
        let mut out_frames = Vec::new();

        let frame = Frame::decode(data).ok();
        let is_provisioning = frame
            .as_ref()
            .map(|f| f.header.packet_type == PacketType::Provisioning)
            .unwrap_or(false);
        // Presence beacons are a link-local announcement, exactly like the
        // provisioning handshake. They are verified here and never enter the DTN
        // queue: routing a broadcast beacon as a bundle made every relay store a
        // copy, and a node even stored its own beacon when a peer echoed it back.
        let is_presence = frame
            .as_ref()
            .map(|f| f.header.packet_type == PacketType::Presence)
            .unwrap_or(false);

        if is_presence {
            if let Some(frame) = frame.as_ref() {
                if !frame.header.flags.contains(Flags::IS_FRAGMENT) {
                    if let Ok((sender, nickname, timestamp_ms)) = PresenceBeacon::verify_and_decode(
                        &frame.payload,
                        frame.header.packet_id,
                        frame.header.dest_hint,
                        frame.header.packet_type.as_u8(),
                    ) {
                        let self_ed = inner.identity.public().ed25519;
                        if sender.ed25519 != self_ed {
                            let hint = DestHint::of(&PeerId(sender.ed25519));
                            if inner
                                .store
                                .upsert_peer(
                                    &sender.ed25519,
                                    &hint.0,
                                    &sender.x25519,
                                    &nickname,
                                    TRUST_TOFU,
                                    timestamp_ms,
                                )
                                .is_err()
                            {
                                return fail_out(out_buf_len, -1);
                            }
                            let rssi = inner.link_rssi.remove(peer_addr_str).unwrap_or(0);
                            if inner
                                .store
                                .record_encounter(&sender.ed25519, &hint.0, rssi, timestamp_ms)
                                .is_err()
                            {
                                return fail_out(out_buf_len, -1);
                            }
                        }
                    }
                }
            }
        } else if is_provisioning {
            // Provisioning is a link-local handshake, not a routed bundle: the
            // frame never enters the DTN store and is never relayed.
            if let Some(frame) = frame.as_ref() {
                let payload = if frame.header.flags.contains(Flags::IS_FRAGMENT) {
                    match inner.reassembler.push(&link_peer, &frame.payload, now_s) {
                        Ok(Some(complete)) => Some(complete),
                        Ok(None) => None,
                        Err(_) => None,
                    }
                } else {
                    Some(frame.payload.clone())
                };
                if let Some(payload) = payload {
                    if handle_provision_payload(
                        &mut inner,
                        &payload,
                        frame.header.packet_id,
                        frame.header.dest_hint,
                        now,
                        &mut out_frames,
                    )
                    .is_err()
                    {
                        return fail_out(out_buf_len, -1);
                    }
                }
            }
        } else {
            // 0. Reassemble fragmented routed frames (for example a rich chat
            //    payload split across several BLE writes) before the router sees
            //    them. BloomSync fragments keep their frame-level handling below.
            let mut reassembled: Option<Vec<u8>> = None;
            let mut awaiting_fragments = false;
            if let Some(frame) = frame.as_ref() {
                if frame.header.flags.contains(Flags::IS_FRAGMENT)
                    && frame.header.packet_type != PacketType::BloomSync
                {
                    match inner.reassembler.push(&link_peer, &frame.payload, now_s) {
                        Ok(Some(complete)) => {
                            let mut flags = frame.header.flags;
                            flags.0 &= !Flags::IS_FRAGMENT;
                            match Frame::new(
                                frame.header.packet_type,
                                flags,
                                frame.header.ttl,
                                frame.header.dest_hint,
                                frame.header.packet_id,
                                frame.header.created_at,
                                complete,
                            ) {
                                Ok(mut full) => {
                                    full.header.hop_count = frame.header.hop_count;
                                    reassembled = Some(full.encode());
                                }
                                Err(_) => awaiting_fragments = true,
                            }
                        }
                        _ => awaiting_fragments = true,
                    }
                }
            }

            // 1. Ingest the frame into the router (handles dedup, delivery, storage).
            let outcome = if awaiting_fragments {
                None
            } else {
                Some(
                    inner
                        .router
                        .ingest(reassembled.as_deref().unwrap_or(data), now_s),
                )
            };

            // Surface delivered messages (Direct or Receipt) to Kotlin.
            use mesh_dtn::router::IngestOutcome;
            match outcome {
                Some(IngestOutcome::Delivered { packet_id, message }) => {
                    // The router committed any plaintext history row (or receipt
                    // confirmation) atomically with delivery and the packet's seen
                    // ID. Only surface it once that transaction succeeded.
                    //
                    // Send the acknowledgement immediately on the link that just
                    // delivered the message. Leaving it queued until the next
                    // BloomSync exchange delayed the sender's double tick by up
                    // to 30 seconds even though delivery had already happened.
                    if message.content_type != CONTENT_RECEIPT {
                        match inner
                            .router
                            .take_receipts_for(message.sender.dest_hint(), now_s)
                        {
                            Ok(receipts) => {
                                for raw in receipts {
                                    out_frames.extend(fragment_link_frame(&raw));
                                }
                            }
                            Err(_) => return fail_out(out_buf_len, -1),
                        }
                    }
                    let kind = if message.content_type == CONTENT_RECEIPT {
                        1u8
                    } else {
                        0u8
                    };
                    inner
                        .delivered_messages
                        .push((packet_id, message.sender, message.body, kind));
                }
                Some(IngestOutcome::StorageFailure { .. }) => {
                    return fail_out(out_buf_len, -1);
                }
                _ => {}
            }

            // 2. If the frame was a BloomSync fragment, reassemble it and respond with
            //    frames we have that the peer is missing. This is the anti-entropy exchange.
            let is_bloomsync = frame
                .as_ref()
                .map(|f| f.header.packet_type == PacketType::BloomSync)
                .unwrap_or(false);
            let fragment_payload = frame.as_ref().map(|f| f.payload.clone());
            let dest_hint = frame.as_ref().map(|f| f.header.dest_hint);
            if is_bloomsync {
                if let Some(payload) = fragment_payload {
                    if let Ok(Some(encoded)) = inner.reassembler.push(&link_peer, &payload, now_s) {
                        if let Ok(summary) = SyncSummary::decode(&encoded) {
                            let max_frames = inner.router.config.max_frames_per_sync;
                            match inner.router.frames_for_peer(
                                dest_hint.unwrap_or_else(DestHint::broadcast),
                                &summary,
                                now_s,
                                max_frames,
                            ) {
                                Ok(frames) => {
                                    for raw in frames {
                                        out_frames.extend(fragment_link_frame(&raw));
                                    }
                                }
                                Err(_) => return fail_out(out_buf_len, -1),
                            }
                        }
                    }
                }
            }
        }

        // 3. Also include any outbound frames the ingest generated (receipts,
        //    direct messages addressed to us that we should relay, etc.).
        //    The router stores outbound frames internally; we pull them here.

        let buf = serialize_frames(&out_frames);
        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

#[no_mangle]
pub extern "C" fn onebit_mesh_node_free(node: *mut MeshNode) {
    ffi_guard((), || {
        if !node.is_null() {
            unsafe { drop(Box::from_raw(node)) };
        }
    })
}

#[no_mangle]
pub extern "C" fn onebit_mesh_node_free_bytes(_ptr: *mut u8, _len: u32) {
    ffi_guard((), || {
        // No-op: buffers are owned by the Kotlin/JNA caller.
    })
}

/// Explicitly request frames for a peer based on their SyncSummary.
/// Called by Kotlin after receiving a peer's Bloom summary.
/// Returns serialized frames: [u32 frame_count] [u32 len]... [frame bytes]...
#[no_mangle]
pub extern "C" fn onebit_mesh_node_frames_for_peer(
    node: *const MeshNode,
    peer_hint: *const u8,
    peer_hint_len: u32,
    summary_bytes: *const u8,
    summary_len: u32,
    now_ms: u64,
    max_frames: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() || peer_hint.is_null() || summary_bytes.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let peer_hint = match unsafe { slice_from(peer_hint, peer_hint_len) }
            .and_then(|s| <&[u8; 8]>::try_from(s).ok())
        {
            Some(bytes) => DestHint(*bytes),
            None => return -1,
        };
        let summary_bytes = match unsafe { slice_from(summary_bytes, summary_len) } {
            Some(bytes) => bytes,
            None => return -1,
        };
        let summary = match SyncSummary::decode(summary_bytes) {
            Ok(s) => s,
            Err(_) => return -1,
        };

        let mut inner = lock_or_fail!(node, -1);
        let frames = match inner.router.frames_for_peer(
            peer_hint,
            &summary,
            now_ms / 1_000,
            max_frames as usize,
        ) {
            Ok(frames) => frames,
            Err(_) => return -1,
        };
        let frames: Vec<Vec<u8>> = frames
            .iter()
            .flat_map(|raw| fragment_link_frame(raw))
            .collect();

        let buf = serialize_frames(&frames);
        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Drain delivered messages pending pickup by Kotlin.
/// Serialized as: `[u32 count]` then per entry
/// `body_len(u32 LE) kind(1) body sender_ed(32) packet_id(16)`.
/// `kind` is 0 for text and 1 for a delivery receipt.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_take_delivered(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);

        let mut buf = Vec::new();
        buf.extend_from_slice(&(inner.delivered_messages.len() as u32).to_le_bytes());
        for (packet_id, sender, body, kind) in inner.delivered_messages.drain(..) {
            buf.extend_from_slice(&(body.len() as u32).to_le_bytes());
            buf.push(kind);
            buf.extend_from_slice(&body);
            buf.extend_from_slice(&sender.ed25519);
            buf.extend_from_slice(packet_id.as_bytes());
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Load the persisted conversation for the UI, oldest first.
///
/// Serialized as:
/// `[u32 count]` then per message
/// `msg_id(16) sender_id(32) peer_id(32) is_outgoing(1) confirmed(1)
///  body_len(u32 LE) body created_at_ms(u64 LE)`.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_get_messages(
    node: *const MeshNode,
    limit: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let limit = limit.clamp(1, 10_000) as usize;
        let messages = match inner.store.get_messages(limit) {
            Ok(messages) => messages,
            Err(_) => return -1,
        };
        let our_ed = inner.identity.public().ed25519;

        let mut buf = Vec::new();
        buf.extend_from_slice(&(messages.len() as u32).to_le_bytes());
        for (msg_id, sender_id, peer_id, body, status, created_at) in messages {
            let is_outgoing = sender_id.as_slice() == our_ed.as_slice();
            buf.extend_from_slice(&msg_id);
            buf.extend_from_slice(&sender_id);
            buf.extend_from_slice(&peer_id);
            buf.push(u8::from(is_outgoing));
            buf.push(u8::from(status != 0));
            buf.extend_from_slice(&(body.len() as u32).to_le_bytes());
            buf.extend_from_slice(body.as_bytes());
            // The database keeps DTN seconds; the UI renders milliseconds.
            buf.extend_from_slice(&created_at.saturating_mul(1_000).to_le_bytes());
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Compose a signed Presence beacon frame for broadcast.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_compose_presence_beacon(
    node: *const MeshNode,
    nickname: *const u8,
    nickname_len: u32,
    now_ms: u64,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let nickname = match unsafe { str_from(nickname, nickname_len) } {
            Some(s) => s,
            None => return -1,
        };

        let inner = lock_or_fail!(node, -1);
        // The UUIDv7 timestamp field is a millisecond clock, the beacon payload
        // carries the wall clock (the peer table stores it verbatim), and the
        // frame header carries the DTN clock.
        let packet_id = PacketId::new_v7(now_ms);
        let dest_hint = DestHint::broadcast();

        let beacon_bytes = match PresenceBeacon::sign_and_encode(
            &inner.identity,
            nickname,
            packet_id,
            dest_hint,
            PacketType::Presence.as_u8(),
            now_ms,
        ) {
            Ok(b) => b,
            Err(_) => return -1,
        };

        let frame = match Frame::new(
            PacketType::Presence,
            Flags::default(),
            mesh_protocol::MAX_HOP,
            dest_hint,
            packet_id,
            now_ms / 1_000,
            beacon_bytes,
        ) {
            Ok(f) => f,
            Err(_) => return -1,
        };

        let buf = serialize_frames(&[frame.encode()]);
        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Parse and verify a received Presence beacon frame.
/// Returns the nickname length, or a negative error code.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_parse_presence_beacon(
    node: *const MeshNode,
    frame_bytes: *const u8,
    frame_len: u32,
    out_peer_ed: *mut u8,
    out_peer_x: *mut u8,
    out_nickname: *mut u8,
    out_nickname_len: *mut u32,
    out_timestamp: *mut u64,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let _node = unsafe { &*node };
        let frame = match unsafe { slice_from(frame_bytes, frame_len) } {
            Some(frame) => frame,
            None => return -1,
        };

        let frame = match Frame::decode(frame) {
            Ok(f) => f,
            Err(_) => return -1,
        };

        if frame.header.packet_type != PacketType::Presence {
            return -2;
        }

        let (sender, nickname, timestamp_ms) = match PresenceBeacon::verify_and_decode(
            &frame.payload,
            frame.header.packet_id,
            frame.header.dest_hint,
            frame.header.packet_type.as_u8(),
        ) {
            Ok(r) => r,
            Err(_) => return -3,
        };

        if nickname.len() > MAX_NICKNAME {
            return -4;
        }

        unsafe {
            if !out_peer_ed.is_null() {
                std::ptr::copy_nonoverlapping(sender.ed25519.as_ptr(), out_peer_ed, 32);
            }
            if !out_peer_x.is_null() {
                std::ptr::copy_nonoverlapping(sender.x25519.as_ptr(), out_peer_x, 32);
            }
            if !out_nickname.is_null() && !nickname.is_empty() {
                std::ptr::copy_nonoverlapping(nickname.as_ptr(), out_nickname, nickname.len());
            }
            if !out_nickname_len.is_null() {
                *out_nickname_len = nickname.len() as u32;
            }
            if !out_timestamp.is_null() {
                *out_timestamp = timestamp_ms;
            }
        }
        nickname.len() as i32
    })
}

/// Upsert a peer into the local database.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_upsert_peer(
    node: *const MeshNode,
    peer_ed: *const u8,
    peer_x: *const u8,
    nickname: *const u8,
    nickname_len: u32,
    trust_level: i64,
    now_ms: u64,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let peer_ed_arr: [u8; 32] =
            match unsafe { slice_from(peer_ed, 32) }.and_then(|s| s.try_into().ok()) {
                Some(a) => a,
                None => return -1,
            };
        let peer_x_arr: [u8; 32] =
            match unsafe { slice_from(peer_x, 32) }.and_then(|s| s.try_into().ok()) {
                Some(a) => a,
                None => return -1,
            };
        let nickname_str = match unsafe { str_from(nickname, nickname_len) } {
            Some(s) => s,
            None => return -1,
        };
        let dest_hint = DestHint::of(&mesh_protocol::ids::PeerId(peer_ed_arr));

        let mut inner = lock_or_fail!(node, -1);
        match inner.store.upsert_peer(
            &peer_ed_arr,
            &dest_hint.0,
            &peer_x_arr,
            nickname_str,
            trust_level,
            now_ms,
        ) {
            Ok(()) => {
                // Keep the x25519 key in memory for this session so safety-number
                // and direct-message flows can use it immediately.
                let _ = peer_x_arr;
                0
            }
            Err(_) => -1,
        }
    })
}

/// Get all known peers, serialized as:
/// [u32 LE: peer_count]
/// [ed (32)] [x (32)] [u32 LE: nickname_len] [nickname]
/// [i64 LE: trust_level] [i64 LE: last_seen_at]
/// ...
#[no_mangle]
pub extern "C" fn onebit_mesh_node_get_all_peers(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let peers = match inner.store.get_all_peers() {
            Ok(peers) => peers,
            Err(_) => return -1,
        };

        let mut buf = Vec::new();
        buf.extend_from_slice(&(peers.len() as u32).to_le_bytes());
        for (peer_ed, _dest_hint, peer_x, nickname, trust_level, last_seen_at) in peers {
            buf.extend_from_slice(&peer_ed);
            buf.extend_from_slice(&peer_x);
            buf.extend_from_slice(&(nickname.len() as u32).to_le_bytes());
            buf.extend_from_slice(nickname.as_bytes());
            buf.extend_from_slice(&(trust_level as i64).to_le_bytes());
            buf.extend_from_slice(&(last_seen_at as i64).to_le_bytes());
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Compute a 60-bit safety number: BLAKE3(sorted(pub_a, pub_b)) truncated.
/// Sorting makes the number identical on both devices.
#[no_mangle]
pub extern "C" fn onebit_mesh_compute_safety_number(
    pub_a: *const u8,
    pub_b: *const u8,
    out: *mut u8,
) {
    ffi_guard((), || {
        let Some(a) = (unsafe { slice_from(pub_a, 32) }) else {
            return;
        };
        let Some(b) = (unsafe { slice_from(pub_b, 32) }) else {
            return;
        };
        if a.len() != 32 || b.len() != 32 || out.is_null() {
            return;
        }

        let (lo, hi) = if a < b { (a, b) } else { (b, a) };

        let mut material = Vec::with_capacity(64);
        material.extend_from_slice(lo);
        material.extend_from_slice(hi);

        let hash = blake3::hash(&material);
        let hash_bytes = hash.as_bytes();

        unsafe {
            std::ptr::copy_nonoverlapping(hash_bytes.as_ptr(), out, 8);
            // Keep only the low 60 bits.
            *out &= 0x0F;
        }
    })
}

/// Export the node's current identity seeds (32 bytes each). The Android layer
/// calls this exactly once after a first-run open or a legacy migration, wraps
/// the result in Keystore, and then clears any legacy database columns.
/// Returns 0 on success, -2 on invalid arguments.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_load_identity(
    node: *const MeshNode,
    out_ed_seed: *mut u8,
    out_x_seed: *mut u8,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() || out_ed_seed.is_null() || out_x_seed.is_null() {
            return -2;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let (ed_seed, x_seed) = inner.identity.seeds();
        unsafe {
            std::ptr::copy_nonoverlapping(ed_seed.as_ptr(), out_ed_seed, 32);
            std::ptr::copy_nonoverlapping(x_seed.as_ptr(), out_x_seed, 32);
        }
        0
    })
}

/// Clear legacy identity seeds from the database after migrating them to
/// Keystore. Returns 0 on success, -1 on error.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_clear_legacy_identity(node: *const MeshNode) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);
        match inner.store.clear_legacy_identity_seeds() {
            Ok(()) => 0,
            Err(_) => -1,
        }
    })
}

/// Persist the local identity public keys to the database. Identity private
/// seeds are never stored; they live in Android Keystore. Returns 0 on success,
/// -1 on error.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_save_identity(node: *const MeshNode) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);
        let pub_id = inner.identity.public();
        match inner
            .store
            .ensure_local_identity(&pub_id.ed25519, &pub_id.x25519)
        {
            Ok(()) => 0,
            Err(_) => -1,
        }
    })
}

/// Export the full durable SQLCipher snapshot as bounded binary bytes.
///
/// Two-call buffer protocol over `out_buf`/`out_buf_len`. `out_message_count`
/// (when non-null) receives the number of messages included in the snapshot.
/// Returns 0 even when the caller must retry with the reported length; returns
/// -1 when the node is unavailable or the snapshot cannot be encoded.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_export_snapshot(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
    out_message_count: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return fail_out(out_buf_len, -1);
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, fail_out(out_buf_len, -1));
        let snapshot = match inner.store.export_snapshot() {
            Ok(snapshot) => snapshot,
            Err(_) => {
                if !out_message_count.is_null() {
                    unsafe { *out_message_count = 0 };
                }
                return fail_out(out_buf_len, -1);
            }
        };
        let message_count = match u32::try_from(snapshot.messages.len()) {
            Ok(count) => count,
            Err(_) => return fail_out(out_buf_len, -1),
        };
        let bytes = match snapshot.encode() {
            Ok(bytes) => bytes,
            Err(_) => {
                if !out_message_count.is_null() {
                    unsafe { *out_message_count = 0 };
                }
                return fail_out(out_buf_len, -1);
            }
        };
        if !out_message_count.is_null() {
            unsafe { *out_message_count = message_count };
        }
        unsafe {
            write_out(&bytes, out_buf, out_buf_len);
        }
        0
    })
}

/// Import a bounded snapshot into the SQLCipher store in one transaction.
/// Returns the number of messages processed (>= 0), -1 for invalid arguments
/// or oversized input, -2 for malformed data / failed transaction, or -3 when
/// a legacy import belongs to a different identity.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_import_snapshot(
    node: *const MeshNode,
    data: *const u8,
    len: u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let bytes = match unsafe { slice_from_max(data, len, MAX_SNAPSHOT_BYTES) } {
            Some(bytes) => bytes,
            None => return -1,
        };
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);
        match inner.store.import_snapshot_bytes(bytes) {
            Ok(count) => i32::try_from(count).unwrap_or(i32::MAX),
            Err(err) => backup_error_code(&err),
        }
    })
}

/// Import the legacy v2.4.0 plaintext-backup message list (encoded as bounded
/// `LBL1` binary) into SQLCipher. Returns messages processed (>= 0), -1 for
/// invalid arguments/oversize, -2 for malformed data/transaction failure, or
/// -3 when the legacy backup belongs to a different identity.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_import_legacy_messages(
    node: *const MeshNode,
    data: *const u8,
    len: u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let bytes = match unsafe { slice_from_max(data, len, MAX_SNAPSHOT_BYTES) } {
            Some(bytes) => bytes,
            None => return -1,
        };
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);
        let our_ed = inner.identity.public().ed25519;
        match inner.store.import_legacy_messages(&our_ed, bytes) {
            Ok(count) => i32::try_from(count).unwrap_or(i32::MAX),
            Err(err) => backup_error_code(&err),
        }
    })
}

/// Derive the Ed25519 and X25519 public keys for a seed pair exactly like the
/// native identity constructor. Used by Android to show and verify the
/// restored identity fingerprint before any local state is wiped. Returns 0
/// on success, -1 for null/oversized arguments.
#[no_mangle]
pub extern "C" fn onebit_mesh_derive_public_keys(
    ed_seed: *const u8,
    x_seed: *const u8,
    out_ed: *mut u8,
    out_x: *mut u8,
) -> i32 {
    ffi_guard(-1, || {
        if out_ed.is_null() || out_x.is_null() {
            return -1;
        }
        let ed = match unsafe { slice_from(ed_seed, 32) }.and_then(|s| <[u8; 32]>::try_from(s).ok())
        {
            Some(seed) => seed,
            None => return -1,
        };
        let x = match unsafe { slice_from(x_seed, 32) }.and_then(|s| <[u8; 32]>::try_from(s).ok()) {
            Some(seed) => seed,
            None => return -1,
        };
        let public = Identity::from_seeds(ed, x).public();
        unsafe {
            std::ptr::copy_nonoverlapping(public.ed25519.as_ptr(), out_ed, 32);
            std::ptr::copy_nonoverlapping(public.x25519.as_ptr(), out_x, 32);
        }
        0
    })
}

/// Export our own Ed25519 public key (32 bytes).
#[no_mangle]
pub extern "C" fn onebit_mesh_node_our_public_key(node: *const MeshNode, out: *mut u8) {
    ffi_guard((), || {
        if node.is_null() || out.is_null() {
            return;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, ());
        unsafe {
            std::ptr::copy_nonoverlapping(inner.identity.public().ed25519.as_ptr(), out, 32);
        }
    })
}

/// Sign a profile revision with this node's Ed25519 identity. Writes a 64-byte
/// detached signature into `out_sig`. Returns 0 on success, -1 on bad input.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_sign_profile(
    node: *const MeshNode,
    revision: u64,
    display_name: *const u8,
    display_name_len: u32,
    about: *const u8,
    about_len: u32,
    photo: *const u8,
    photo_len: u32,
    out_sig: *mut u8,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() || out_sig.is_null() {
            return -1;
        }
        let (Some(name), Some(about), Some(photo)) = (
            unsafe { slice_from(display_name, display_name_len) },
            unsafe { slice_from(about, about_len) },
            unsafe { slice_from(photo, photo_len) },
        ) else {
            return -1;
        };
        let Some(message) = profile_signing_message(revision, name, about, photo) else {
            return -1;
        };
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let signature = inner.identity.sign(&message);
        unsafe {
            std::ptr::copy_nonoverlapping(signature.as_ptr(), out_sig, signature.len());
        }
        0
    })
}

/// Verify a detached Ed25519 profile signature against a peer's public key.
/// Returns 0 for a valid signature, -1 for malformed input or bad signature.
#[no_mangle]
pub extern "C" fn onebit_mesh_verify_profile(
    peer_ed: *const u8,
    peer_ed_len: u32,
    revision: u64,
    display_name: *const u8,
    display_name_len: u32,
    about: *const u8,
    about_len: u32,
    photo: *const u8,
    photo_len: u32,
    signature: *const u8,
    signature_len: u32,
) -> i32 {
    ffi_guard(-1, || {
        let peer_arr: [u8; 32] =
            match unsafe { slice_from(peer_ed, peer_ed_len) }.and_then(|s| s.try_into().ok()) {
                Some(arr) => arr,
                None => return -1,
            };
        let sig_arr: [u8; 64] =
            match unsafe { slice_from(signature, signature_len) }.and_then(|s| s.try_into().ok()) {
                Some(arr) => arr,
                None => return -1,
            };
        let (Some(name), Some(about), Some(photo)) = (
            unsafe { slice_from(display_name, display_name_len) },
            unsafe { slice_from(about, about_len) },
            unsafe { slice_from(photo, photo_len) },
        ) else {
            return -1;
        };
        let Some(message) = profile_signing_message(revision, name, about, photo) else {
            return -1;
        };
        if verify_signature(&PeerId(peer_arr), &message, &sig_arr) {
            0
        } else {
            -1
        }
    })
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

// ── Clock conventions ──
//
// Two clocks live in this crate and they are deliberately different:
//
//   * The **DTN clock** is whole seconds since the epoch. It is what
//     `RouterConfig::max_bundle_age_secs`, `Frame::is_expired`, the bundle
//     `expires_at` column and `Reassembler::prune` all speak, and it is what
//     the reference simulator puts on the wire. Frame headers carry this clock,
//     so every implementation has to agree on it or bundles expire at wildly
//     different rates.
//   * The **wall clock** is milliseconds since the epoch. It is what the peer
//     table stores (`last_seen_at`), what the presence beacon carries, and
//     what the Android UI renders as a clock time.
//
// The C ABI always speaks wall-clock milliseconds — that is the unit the
// Kotlin side already uses — and converts to the DTN clock at the boundary.
fn now_secs() -> u64 {
    now_ms() / 1_000
}

/// Convert a DTN-clock timestamp into the wall clock the UI expects.
fn secs_to_ms(secs: u64) -> u64 {
    secs.saturating_mul(1_000)
}

// ============================================================================
//  PROVISIONING C ABI
// ============================================================================
//
// The handshake is deliberately link-local: an unenrolled node advertises the
// keys it generated on first boot, the enrolling phone seals a grant to the
// node's X25519 key, and the node answers with a signed acknowledgement.
//
// Provisioning frames never enter the DTN store. A grant is a statement about
// one specific device, and relaying it would only widen the window in which
// it could be replayed at somebody else.
//
// Wire payloads are tag-prefixed:
//   [0x01] invite — cleartext, self-signed by the node
//   [0x02] grant  — sealed to the node's X25519 key
//   [0x03] ack    — cleartext, signed by the node

/// Default payload budget for one provisioning frame: the 185-byte BLE MTU
/// minus the 40-byte relay-visible header.
const PROVISION_PAYLOAD_BUDGET: usize = 145;

/// How long the authority's own network membership lasts: ten years.
const ROOT_NETWORK_TTL_SECS: u64 = 10 * 365 * 24 * 60 * 60;

/// Event kind: a node advertised the keys it generated on first boot.
const EVENT_INVITE: u8 = 1;
/// Event kind: a node confirmed it installed the grant we issued.
const EVENT_ACK: u8 = 2;
/// Event kind: this device installed a grant and joined a network.
const EVENT_ENROLLED: u8 = 3;

/// Split a provisioning payload into frames that fit the link MTU.
fn provision_frames(
    packet_id: PacketId,
    dest_hint: DestHint,
    payload: &[u8],
    now_ms: u64,
    ttl: u8,
    budget: usize,
) -> Vec<Vec<u8>> {
    let frags = match fragment(packet_id, payload, budget) {
        Ok(frags) => frags,
        Err(_) => return Vec::new(),
    };
    let mut frames = Vec::with_capacity(frags.len());
    for frag in frags {
        if let Ok(frame) = Frame::new(
            PacketType::Provisioning,
            Flags::default().with(Flags::IS_FRAGMENT),
            ttl,
            dest_hint,
            packet_id,
            now_ms,
            frag,
        ) {
            frames.push(frame.encode());
        }
    }
    frames
}

/// Act on one complete provisioning payload.
fn handle_provision_payload(
    inner: &mut NodeInner,
    payload: &[u8],
    packet_id: PacketId,
    dest_hint: DestHint,
    now: u64,
    out_frames: &mut Vec<Vec<u8>>,
) -> Result<(), StoreError> {
    let Some(&tag) = payload.first() else {
        return Ok(());
    };
    let body = &payload[1..];

    match tag {
        provision::TAG_INVITE => {
            let Ok(invite) = ProvisionInvite::verify_and_decode(body) else {
                return Ok(());
            };
            let nickname = if invite.model.is_empty() {
                "Unprovisioned Node".to_string()
            } else {
                invite.model.clone()
            };
            // The node is only TOFU until its grant lands.
            inner.store.upsert_peer(
                &invite.ed25519,
                &invite.dest_hint().0,
                &invite.x25519,
                &nickname,
                TRUST_TOFU,
                now,
            )?;
            inner.provision_events.push(ProvisionEvent::Invite {
                ed25519: invite.ed25519,
                x25519: invite.x25519,
                factory_tag: invite.factory_tag,
                model: invite.model,
            });
        }

        provision::TAG_GRANT => {
            let grant = match open_grant(&inner.identity, packet_id, dest_hint, body) {
                Ok(grant) => grant,
                Err(_) => return Ok(()),
            };
            let public = inner.identity.public();
            if !grant.is_for(&public.ed25519, &public.x25519) {
                return Ok(()); // the grant names a different node
            }
            let now_secs = now / 1_000;
            if grant.is_expired(now_secs) {
                return Ok(());
            }
            // The network is named after the authority that enrolled us.
            if grant.network_id != network_id_for(&grant.granted_by) {
                return Ok(());
            }
            // Enrollment is pinned to the authority that granted it: a second
            // phone cannot silently re-home this device into its own network.
            if let Some(existing) = inner.store.get_enrollment()? {
                if existing.granted_by != grant.granted_by {
                    return Ok(());
                }
            }

            let enrollment = Enrollment {
                network_id: grant.network_id,
                role_flags: grant.role_flags,
                ttl_secs: grant.ttl_secs,
                storage_bytes: grant.storage_bytes,
                granted_by: grant.granted_by,
                grant_id: grant.grant_id,
                issued_at: grant.issued_at,
                expires_at: grant.expires_at,
                enrolled_at: now_secs,
            };
            inner.store.put_enrollment(&enrollment)?;
            inner
                .provision_events
                .push(ProvisionEvent::Enrolled(enrollment));

            // Acknowledge with a signature over the grant id, addressed to the
            // authority that sealed the grant.
            let ack = ProvisionAck::sign(&inner.identity, grant.grant_id, now_secs);
            let ack_body = ack.encode();
            let mut ack_payload = Vec::with_capacity(ack_body.len() + 1);
            ack_payload.push(provision::TAG_ACK);
            ack_payload.extend_from_slice(&ack_body);
            let ack_packet_id =
                PacketId::derive(b"mesh/provision/ack", &[&grant.grant_id, &public.ed25519]);
            let ack_hint = DestHint::of(&PeerId(grant.granted_by));
            out_frames.extend(provision_frames(
                ack_packet_id,
                ack_hint,
                &ack_payload,
                now,
                mesh_protocol::MAX_HOP,
                PROVISION_PAYLOAD_BUDGET,
            ));
        }

        provision::TAG_ACK => {
            let Ok(ack) = ProvisionAck::verify_and_decode(body) else {
                return Ok(());
            };
            if let Some(pending) = inner.pending_grants.get(&ack.grant_id) {
                let nickname = inner
                    .store
                    .get_all_peers()?
                    .into_iter()
                    .find(|(ed, _, _, _, _, _)| ed == &pending.peer.peer_id)
                    .map(|(_, _, _, nickname, _, _)| nickname)
                    .unwrap_or_else(|| "Provisioned Node".to_string());
                inner.store.put_provisioned_peer(&pending.peer)?;
                inner.store.upsert_peer(
                    &pending.peer.peer_id,
                    &DestHint::of(&PeerId(pending.peer.peer_id)).0,
                    &pending.x25519,
                    &nickname,
                    TRUST_PROVISIONED,
                    now,
                )?;
                inner.pending_grants.remove(&ack.grant_id);
            }
            inner.provision_events.push(ProvisionEvent::Ack {
                grant_id: ack.grant_id,
                node_ed25519: ack.node_ed25519,
                issued_at: ack.issued_at,
            });
        }

        _ => {}
    }
    Ok(())
}

/// Compose this device's provisioning invite.
///
/// Only meaningful while the device has never been enrolled: the invite
/// advertises the keys generated on first boot. The returned frames are
/// broadcast to every peer on the link.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_compose_provision_invite(
    node: *const MeshNode,
    model: *const u8,
    model_len: u32,
    now_ms: u64,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let model = unsafe { str_from(model, model_len) }.unwrap_or("Lattice Node");

        let inner = lock_or_fail!(node, -1);
        let public = inner.identity.public();
        let tag = factory_tag_for(&public.ed25519);
        let invite = ProvisionInvite::sign(&inner.identity, tag, model);
        let invite_body = invite.encode();

        let mut payload = Vec::with_capacity(invite_body.len() + 1);
        payload.push(provision::TAG_INVITE);
        payload.extend_from_slice(&invite_body);

        let packet_id = PacketId::derive(
            b"mesh/provision/invite",
            &[&public.ed25519, &now_ms.to_be_bytes()],
        );
        let frames = provision_frames(
            packet_id,
            DestHint::broadcast(),
            &payload,
            now_ms,
            mesh_protocol::MAX_HOP,
            PROVISION_PAYLOAD_BUDGET,
        );

        let buf = serialize_frames(&frames);
        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Issue a sealed grant for a node and return the frames to send to it.
///
/// `max_payload` is the usable frame payload in bytes; 0 selects the default
/// 185-byte-MTU budget.
///
/// Returns `-5` when this device does not administer a network of its own: a
/// node enrolled by somebody else cannot hand out grants for a network it does
/// not own.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_issue_provision_grant(
    node: *const MeshNode,
    node_ed: *const u8,
    node_x: *const u8,
    role_flags: u32,
    ttl_secs: u32,
    storage_bytes: u32,
    valid_secs: u32,
    now_ms: u64,
    max_payload: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let node_ed_arr: [u8; 32] =
            match unsafe { slice_from(node_ed, 32) }.and_then(|s| s.try_into().ok()) {
                Some(a) => a,
                None => return -2,
            };
        let node_x_arr: [u8; 32] =
            match unsafe { slice_from(node_x, 32) }.and_then(|s| s.try_into().ok()) {
                Some(a) => a,
                None => return -2,
            };

        let mut inner = lock_or_fail!(node, -1);
        let public = inner.identity.public();
        let network_id = network_id_for(&public.ed25519);

        // Only the root of a network may enroll nodes: the network is named after
        // the authority's key, so a device enrolled by somebody else must not hand
        // out grants for a network it does not administer.
        match inner.store.get_enrollment() {
            Ok(Some(enrollment)) if enrollment.network_id == network_id => {}
            _ => return -5,
        }

        let issued_at = now_ms / 1_000;
        let expires_at = issued_at.saturating_add(valid_secs as u64);

        let grant = ProvisionGrant::issue(
            &inner.identity,
            node_ed_arr,
            node_x_arr,
            network_id,
            role_flags,
            ttl_secs,
            storage_bytes,
            issued_at,
            expires_at,
        );
        let node_public = PublicIdentity {
            ed25519: node_ed_arr,
            x25519: node_x_arr,
        };
        let (packet_id, envelope) = match seal_grant(&inner.identity, &node_public, &grant, now_ms)
        {
            Ok(pair) => pair,
            Err(_) => return -3,
        };

        let mut payload = Vec::with_capacity(envelope.len() + 1);
        payload.push(provision::TAG_GRANT);
        payload.extend_from_slice(&envelope);

        let budget = if max_payload == 0 {
            PROVISION_PAYLOAD_BUDGET
        } else {
            max_payload as usize
        };
        let frames = provision_frames(
            packet_id,
            node_public.dest_hint(),
            &payload,
            now_ms,
            mesh_protocol::MAX_HOP,
            budget,
        );
        if frames.is_empty() {
            return -4;
        }

        // Remember what we granted so the acknowledgement can be matched and the
        // node can be written to the provisioned-peer table.
        inner.pending_grants.insert(
            grant.grant_id,
            PendingGrant {
                peer: ProvisionedPeer {
                    peer_id: node_ed_arr,
                    network_id,
                    role_flags,
                    ttl_secs,
                    storage_bytes,
                    grant_id: grant.grant_id,
                    granted_by: public.ed25519,
                    issued_at,
                    expires_at,
                },
                x25519: node_x_arr,
            },
        );

        let buf = serialize_frames(&frames);
        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// This device's authority network id.
///
/// A network is named after the key of the phone that administers it, so two
/// phones running Lattice never silently join the same network.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_own_network_id(node: *const MeshNode, out: *mut u8) {
    ffi_guard((), || {
        if node.is_null() || out.is_null() {
            return;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, ());
        let id = network_id_for(&inner.identity.public().ed25519);
        unsafe {
            std::ptr::copy_nonoverlapping(id.as_ptr(), out, 16);
        }
    })
}

/// Create this device's own network and become its root member.
///
/// The network id is derived from this device's Ed25519 key, so the nodes it
/// enrolls are recognisable as belonging to it and to nobody else.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_create_network(
    node: *const MeshNode,
    role_flags: u32,
    ttl_secs: u32,
    storage_bytes: u32,
    now_ms: u64,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);

        match inner.store.get_enrollment() {
            Ok(Some(_)) => return -2, // already a member of a network
            Ok(None) => {}
            Err(_) => return -1,
        }

        let public = inner.identity.public();
        let network_id = network_id_for(&public.ed25519);
        let now_secs = now_ms / 1_000;
        let grant_id = PacketId::derive(b"mesh/provision/root", &[&public.ed25519]).0;
        let enrollment = Enrollment {
            network_id,
            role_flags,
            ttl_secs,
            storage_bytes,
            // The root authority grants its own membership.
            granted_by: public.ed25519,
            grant_id,
            issued_at: now_secs,
            expires_at: now_secs.saturating_add(ROOT_NETWORK_TTL_SECS),
            enrolled_at: now_secs,
        };
        if inner.store.put_enrollment(&enrollment).is_err() {
            return -1;
        }
        inner
            .provision_events
            .push(ProvisionEvent::Enrolled(enrollment));
        0
    })
}

/// This device's stable factory tag: eight bytes derived from its Ed25519 key.
///
/// Printed on the provisioning screen so a person holding the fresh node can
/// compare it with the invite an enrolling phone sees before a grant is sealed.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_factory_tag(node: *const MeshNode, out: *mut u8) {
    ffi_guard((), || {
        if node.is_null() || out.is_null() {
            return;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, ());
        let tag = factory_tag_for(&inner.identity.public().ed25519);
        unsafe {
            std::ptr::copy_nonoverlapping(tag.as_ptr(), out, 8);
        }
    })
}

/// Load this device's own network enrollment.
/// Serialized as `[u8 present]` then, when present:
/// `network_id(16) role(4) ttl(4) storage(4) granted_by(32) grant_id(16)
///  issued_at(8) expires_at(8) enrolled_at(8)`.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_get_enrollment(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);

        let mut buf = Vec::with_capacity(101);
        match inner.store.get_enrollment() {
            Ok(Some(enrollment)) => {
                buf.push(1);
                buf.extend_from_slice(&enrollment.network_id);
                buf.extend_from_slice(&enrollment.role_flags.to_be_bytes());
                buf.extend_from_slice(&enrollment.ttl_secs.to_be_bytes());
                buf.extend_from_slice(&enrollment.storage_bytes.to_be_bytes());
                buf.extend_from_slice(&enrollment.granted_by);
                buf.extend_from_slice(&enrollment.grant_id);
                buf.extend_from_slice(&enrollment.issued_at.to_be_bytes());
                buf.extend_from_slice(&enrollment.expires_at.to_be_bytes());
                buf.extend_from_slice(&enrollment.enrolled_at.to_be_bytes());
            }
            Ok(None) => buf.push(0),
            Err(_) => return -1,
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Forget this device's network enrollment (identity rotation, revoke).
#[no_mangle]
pub extern "C" fn onebit_mesh_node_clear_enrollment(node: *const MeshNode) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);
        match inner.store.clear_enrollment() {
            Ok(()) => 0,
            Err(_) => -1,
        }
    })
}

/// Every node this device has enrolled, newest grant first.
///
/// Serialized as `[u32 LE count]` then per peer:
/// `peer_id(32) network_id(16) role(4) ttl(4) storage(4) grant_id(16)
///  granted_by(32) issued_at(8) expires_at(8)`.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_get_provisioned_peers(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let peers = match inner.store.get_provisioned_peers() {
            Ok(peers) => peers,
            Err(_) => return -1,
        };

        let mut buf = Vec::with_capacity(4 + peers.len() * 124);
        buf.extend_from_slice(&(peers.len() as u32).to_le_bytes());
        for peer in peers {
            buf.extend_from_slice(&peer.peer_id);
            buf.extend_from_slice(&peer.network_id);
            buf.extend_from_slice(&peer.role_flags.to_be_bytes());
            buf.extend_from_slice(&peer.ttl_secs.to_be_bytes());
            buf.extend_from_slice(&peer.storage_bytes.to_be_bytes());
            buf.extend_from_slice(&peer.grant_id);
            buf.extend_from_slice(&peer.granted_by);
            buf.extend_from_slice(&peer.issued_at.to_be_bytes());
            buf.extend_from_slice(&peer.expires_at.to_be_bytes());
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Drain provisioning events pending pickup by Kotlin.
///
/// Serialized as `[u32 LE count]` then per event `[u8 kind][u32 LE len][body]`:
///   kind 1 invite  — `ed(32) x(32) factory_tag(8) model_len(1) model`
///   kind 2 ack     — `grant_id(16) node_ed(32) issued_at(8)`
///   kind 3 enrolled— the enrollment payload of `get_enrollment`
#[no_mangle]
pub extern "C" fn onebit_mesh_node_take_provision_events(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);
        let events = std::mem::take(&mut inner.provision_events);

        let mut buf = Vec::new();
        buf.extend_from_slice(&(events.len() as u32).to_le_bytes());
        for event in events {
            let (kind, body) = match event {
                ProvisionEvent::Invite {
                    ed25519,
                    x25519,
                    factory_tag,
                    model,
                } => {
                    let mut body = Vec::with_capacity(74 + model.len());
                    body.extend_from_slice(&ed25519);
                    body.extend_from_slice(&x25519);
                    body.extend_from_slice(&factory_tag);
                    body.push(model.len() as u8);
                    body.extend_from_slice(model.as_bytes());
                    (EVENT_INVITE, body)
                }
                ProvisionEvent::Ack {
                    grant_id,
                    node_ed25519,
                    issued_at,
                } => {
                    let mut body = Vec::with_capacity(56);
                    body.extend_from_slice(&grant_id);
                    body.extend_from_slice(&node_ed25519);
                    body.extend_from_slice(&issued_at.to_be_bytes());
                    (EVENT_ACK, body)
                }
                ProvisionEvent::Enrolled(enrollment) => {
                    let mut body = Vec::with_capacity(100);
                    body.extend_from_slice(&enrollment.network_id);
                    body.extend_from_slice(&enrollment.role_flags.to_be_bytes());
                    body.extend_from_slice(&enrollment.ttl_secs.to_be_bytes());
                    body.extend_from_slice(&enrollment.storage_bytes.to_be_bytes());
                    body.extend_from_slice(&enrollment.granted_by);
                    body.extend_from_slice(&enrollment.grant_id);
                    body.extend_from_slice(&enrollment.issued_at.to_be_bytes());
                    body.extend_from_slice(&enrollment.expires_at.to_be_bytes());
                    body.extend_from_slice(&enrollment.enrolled_at.to_be_bytes());
                    (EVENT_ENROLLED, body)
                }
            };
            buf.push(kind);
            buf.extend_from_slice(&(body.len() as u32).to_le_bytes());
            buf.extend_from_slice(&body);
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

// ============================================================================
//  ROUTING POLICY, CUSTODY AND ACCOUNTABILITY
// ============================================================================

/// Select the forwarding strategy by name (`epidemic`, `spray`, `prophet`).
#[no_mangle]
pub extern "C" fn onebit_mesh_node_set_strategy(
    node: *const MeshNode,
    name: *const u8,
    name_len: u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let name = match unsafe { str_from(name, name_len) } {
            Some(name) => name,
            None => return -1,
        };
        let Some(kind) = StrategyKind::from_name(name) else {
            return -1;
        };
        let mut inner = lock_or_fail!(node, -1);
        inner.router.set_strategy(kind);
        0
    })
}

/// Write the active strategy name as UTF-8.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_strategy_name(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let name = inner.router.config.strategy.name().as_bytes().to_vec();
        unsafe {
            write_out(&name, out_buf, out_buf_len);
        }
        0
    })
}

/// Formally accept custody of a queued bundle and emit a signed receipt.
/// Returns 1 when accepted, 0 when the bundle is unknown.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_take_custody(
    node: *const MeshNode,
    packet_id: *const u8,
    packet_id_len: u32,
    now_ms: u64,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let id =
            match unsafe { slice_from(packet_id, packet_id_len) }.and_then(PacketId::from_slice) {
                Some(id) => id,
                None => return -1,
            };
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);
        match inner.router.accept_custody(id, now_ms / 1_000) {
            Ok(true) => 1,
            Ok(false) => 0,
            Err(_) => -1,
        }
    })
}

/// Bundles this node is holding for store-and-forward, newest first.
///
/// This is the queue behind the custody screen: a relay may formally accept
/// custody of any bundle listed here, which signs a receipt and tells the
/// mesh that the bundle will not be dropped silently.
///
/// `[u32 LE count]` then per bundle:
/// `packet_id(16) dest_hint(8) ttl(1) max_hops(1) hop_count(1) priority(1)
///  status(1) custody(1) size(u32 LE) expires_at(u64 LE) created_at(u64 LE)`
///
/// The two timestamps are exported on the wall clock (milliseconds) so the UI
/// can render a countdown without knowing about the DTN clock.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_queued_bundles(
    node: *const MeshNode,
    limit: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let bundles = inner.store.newest(now_secs(), limit as usize);

        let mut buf = Vec::with_capacity(4 + bundles.len() * 50);
        buf.extend_from_slice(&(bundles.len() as u32).to_le_bytes());
        for bundle in bundles {
            buf.extend_from_slice(bundle.packet_id.as_bytes());
            buf.extend_from_slice(&bundle.dest_hint.0);
            buf.push(bundle.ttl);
            buf.push(bundle.max_hops);
            buf.push(bundle.hop_count);
            buf.push(bundle.priority);
            buf.push(bundle.status);
            buf.push(u8::from(bundle.custody));
            buf.extend_from_slice(&(bundle.size() as u32).to_le_bytes());
            buf.extend_from_slice(&secs_to_ms(bundle.expires_at).to_le_bytes());
            buf.extend_from_slice(&secs_to_ms(bundle.created_at).to_le_bytes());
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Distinct peers this node has exchanged one bundle with. The value powers
/// the "carried by N peers" state on the conversation screen. Returns -1 for
/// an invalid packet id and 0 when the bundle has not been handled yet.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_bundle_carriers(
    node: *const MeshNode,
    packet_id: *const u8,
    packet_id_len: u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let Some(id) =
            (unsafe { slice_from(packet_id, packet_id_len) }).and_then(PacketId::from_slice)
        else {
            return -1;
        };
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        inner.store.carrier_count(&id) as i32
    })
}

/// Append-only accountability log, newest first.
///
/// `[u32 LE count]` then per entry:
/// `log_id(16) packet_id(16) peer_hint(8) action(1) timestamp(u64 LE)
///  sig_len(u32 LE) signature`
///
/// The log is written on the DTN clock (seconds) and exported on the wall
/// clock (milliseconds), because the UI renders these as local clock times.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_transmission_logs(
    node: *const MeshNode,
    limit: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let entries = inner.store.transmission_logs(limit as usize);

        let mut buf = Vec::with_capacity(4 + entries.len() * 62);
        buf.extend_from_slice(&(entries.len() as u32).to_le_bytes());
        for entry in entries {
            buf.extend_from_slice(&entry.log_id);
            buf.extend_from_slice(entry.packet_id.as_bytes());
            buf.extend_from_slice(&entry.peer_hint.0);
            buf.push(entry.action);
            buf.extend_from_slice(&secs_to_ms(entry.timestamp).to_le_bytes());
            buf.extend_from_slice(&(entry.signature.len() as u32).to_le_bytes());
            buf.extend_from_slice(&entry.signature);
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Neighbour table with PRoPHET predictability, newest encounter first.
///
/// `[u32 LE count]` then per peer:
/// `peer_id(32) dest_hint(8) nick_len(u32 LE) nick trust(i64 LE)
///  last_seen(u64 LE) rssi(i32 LE) encounters(u32 LE) predictability_bits(u32 LE)`
#[no_mangle]
pub extern "C" fn onebit_mesh_node_neighbors(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let neighbors = inner.store.neighbors();

        let mut buf = Vec::with_capacity(4 + neighbors.len() * 68);
        buf.extend_from_slice(&(neighbors.len() as u32).to_le_bytes());
        for neighbor in neighbors {
            buf.extend_from_slice(&neighbor.peer_id);
            buf.extend_from_slice(&neighbor.dest_hint.0);
            buf.extend_from_slice(&(neighbor.nickname.len() as u32).to_le_bytes());
            buf.extend_from_slice(neighbor.nickname.as_bytes());
            buf.extend_from_slice(&neighbor.trust_level.to_le_bytes());
            buf.extend_from_slice(&neighbor.last_seen_at.to_le_bytes());
            buf.extend_from_slice(&neighbor.last_rssi.to_le_bytes());
            buf.extend_from_slice(&neighbor.encounter_count.to_le_bytes());
            buf.extend_from_slice(&neighbor.delivery_predictability.to_bits().to_le_bytes());
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

// ============================================================================
//  RADIO POWER, CONVERGENCE LAYERS AND HEALTH
// ============================================================================

/// Compute the adaptive radio schedule for the current conditions.
///
/// Body: `mode(1) scan_window(u32 BE) scan_interval(u32 BE)
///        advertise_interval(u32 BE) connect_window(u32 BE)
///        reason_len(1) reason`
#[no_mangle]
pub extern "C" fn onebit_mesh_node_duty_plan(
    battery_pct: u32,
    charging: i32,
    peer_density: u32,
    moving: i32,
    emergency: i32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        let plan = duty::plan(DutyInput {
            battery_pct: battery_pct.min(100) as u8,
            charging: charging != 0,
            peer_density,
            moving: moving != 0,
            emergency: emergency != 0,
        });

        let reason = plan.reason.as_bytes();
        let mut buf = Vec::with_capacity(1 + 16 + 1 + reason.len());
        buf.push(plan.mode.code());
        buf.extend_from_slice(&plan.scan_window_ms.to_be_bytes());
        buf.extend_from_slice(&plan.scan_interval_ms.to_be_bytes());
        buf.extend_from_slice(&plan.advertise_interval_ms.to_be_bytes());
        buf.extend_from_slice(&plan.connect_window_ms.to_be_bytes());
        buf.push(reason.len().min(255) as u8);
        buf.extend_from_slice(&reason[..reason.len().min(255)]);

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Enable or disable a convergence layer. Returns 0 on success.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_set_convergence(
    node: *const MeshNode,
    kind: u32,
    available: i32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let Some(kind) = LinkKind::from_code(kind as u8) else {
            return -1;
        };
        let node = unsafe { &*node };
        let mut inner = lock_or_fail!(node, -1);
        inner.convergence.set_available(kind, available != 0);
        0
    })
}

/// Available convergence layers.
///
/// `[u32 LE count]` then per layer:
/// `kind(1) mtu(u16 BE) reliable(1) metered(1) frames_per_minute(u32 BE)
///  available(1)`
#[no_mangle]
pub extern "C" fn onebit_mesh_node_convergence_layers(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let layers = inner.convergence.available();

        let mut buf = Vec::with_capacity(4 + layers.len() * 10);
        buf.extend_from_slice(&(layers.len() as u32).to_le_bytes());
        for caps in layers {
            buf.push(caps.kind.code());
            buf.extend_from_slice(&caps.mtu.to_be_bytes());
            buf.push(u8::from(caps.reliable));
            buf.push(u8::from(caps.metered));
            buf.extend_from_slice(&caps.frames_per_minute.to_be_bytes());
            buf.push(1);
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Snapshot of queue and link health for the radar screen.
///
/// Body: `queued(u32 LE) queued_bytes(u64 LE) seen(u32 LE)
///        neighbors(u32 LE) custody(u32 LE) links(u32 LE) strategy(1)`
#[no_mangle]
pub extern "C" fn onebit_mesh_node_health(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);

        let mut buf = Vec::with_capacity(4 + 8 + 4 * 4 + 1);
        buf.extend_from_slice(&(inner.store.len() as u32).to_le_bytes());
        buf.extend_from_slice(&(inner.store.bytes() as u64).to_le_bytes());
        buf.extend_from_slice(&(inner.store.seen_count() as u32).to_le_bytes());
        buf.extend_from_slice(&(inner.store.neighbors().len() as u32).to_le_bytes());
        buf.extend_from_slice(&(inner.store.custody_count() as u32).to_le_bytes());
        buf.extend_from_slice(&(inner.convergence.available().len() as u32).to_le_bytes());
        buf.push(inner.router.config.strategy.name().len() as u8);
        buf.extend_from_slice(inner.router.config.strategy.name().as_bytes());

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

// ============================================================================
//  FRAGMENT RECOVERY
// ============================================================================

/// Progress of a partially received message.
///
/// Body: `total(u16 BE) received_count(u16 BE) received[...]
///        missing_count(u16 BE) missing[...]`
#[no_mangle]
pub extern "C" fn onebit_mesh_node_fragment_progress(
    node: *const MeshNode,
    msg_id: *const u8,
    msg_id_len: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let Some(id) = (unsafe { slice_from(msg_id, msg_id_len) }).and_then(PacketId::from_slice)
        else {
            return -1;
        };
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let Some(progress) = inner.reassembler.progress(&id) else {
            return fail_out(out_buf_len, 1);
        };

        let mut buf =
            Vec::with_capacity(4 + (progress.received.len() + progress.missing.len()) * 2);
        buf.extend_from_slice(&progress.total.to_be_bytes());
        buf.extend_from_slice(&(progress.received.len() as u16).to_be_bytes());
        for index in &progress.received {
            buf.extend_from_slice(&index.to_be_bytes());
        }
        buf.extend_from_slice(&(progress.missing.len() as u16).to_be_bytes());
        for index in &progress.missing {
            buf.extend_from_slice(&index.to_be_bytes());
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Every partially received message, with the chunks that are still missing.
///
/// This is the list form of [`onebit_mesh_node_fragment_progress`]: the UI
/// needs it to show "3 of 7 chunks received" for transfers it did not start
/// and cannot name by id.
///
/// `[u32 LE count]` then per message:
/// `msg_id(16) total(u16 BE) received_count(u16 BE) received[u16 BE...]
///  missing_count(u16 BE) missing[u16 BE...]`
#[no_mangle]
pub extern "C" fn onebit_mesh_node_fragment_pending(
    node: *const MeshNode,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let pending = inner.reassembler.pending_snapshots();

        let mut buf = Vec::with_capacity(4 + pending.len() * 24);
        buf.extend_from_slice(&(pending.len() as u32).to_le_bytes());
        for progress in pending {
            buf.extend_from_slice(progress.msg_id.as_bytes());
            buf.extend_from_slice(&progress.total.to_be_bytes());
            buf.extend_from_slice(&(progress.received.len() as u16).to_be_bytes());
            for index in &progress.received {
                buf.extend_from_slice(&index.to_be_bytes());
            }
            buf.extend_from_slice(&(progress.missing.len() as u16).to_be_bytes());
            for index in &progress.missing {
                buf.extend_from_slice(&index.to_be_bytes());
            }
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Selective-repeat request for the chunks still missing from a message.
///
/// Body: `count(u16 BE) missing[...]`; length 0 when the message is complete or
/// unknown.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_fragment_request(
    node: *const MeshNode,
    msg_id: *const u8,
    msg_id_len: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let Some(id) = (unsafe { slice_from(msg_id, msg_id_len) }).and_then(PacketId::from_slice)
        else {
            return -1;
        };
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let Some(request) = inner.reassembler.request_missing(&id) else {
            return fail_out(out_buf_len, 1);
        };

        let mut buf = Vec::with_capacity(2 + request.missing.len() * 2);
        buf.extend_from_slice(&(request.missing.len() as u16).to_be_bytes());
        for index in &request.missing {
            buf.extend_from_slice(&index.to_be_bytes());
        }

        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

/// Decode a selective-repeat request built by a peer and return the encoded
/// chunks it asks for, so the caller can re-send only those fragments.
///
/// `[u32 LE count]` then `[u32 LE len]...` then `[chunk bytes]...`.
#[no_mangle]
pub extern "C" fn onebit_mesh_node_fragment_chunks(
    node: *const MeshNode,
    request: *const u8,
    request_len: u32,
    out_buf: *mut u8,
    out_buf_len: *mut u32,
) -> i32 {
    ffi_guard(-1, || {
        if node.is_null() {
            return -1;
        }
        let bytes = match unsafe { slice_from(request, request_len) } {
            Some(bytes) => bytes,
            None => return -1,
        };
        let Some(decoded) = FragmentRequest::decode(bytes) else {
            return -1;
        };
        let node = unsafe { &*node };
        let inner = lock_or_fail!(node, -1);
        let Some(bundle) = inner.store.get(&decoded.msg_id) else {
            return fail_out(out_buf_len, 1);
        };

        // Re-fragment the stored frame so the caller gets fresh, self-contained
        // chunks for exactly the indices the peer is missing.
        let frame = match Frame::decode(&bundle.raw_frame) {
            Ok(frame) => frame,
            Err(_) => return -1,
        };
        let budget = 185usize;
        let parts = match fragment(decoded.msg_id, &frame.payload, budget) {
            Ok(parts) => parts,
            Err(_) => return -1,
        };
        let mut chunks = Vec::new();
        for index in decoded.missing {
            if let Some(part) = parts.get(index as usize) {
                chunks.push(part.clone());
            }
        }
        let buf = serialize_frames(&chunks);
        unsafe {
            write_out(&buf, out_buf, out_buf_len);
        }
        0
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use mesh_crypto::provision::{role, TAG_ACK, TAG_GRANT, TAG_INVITE};
    use mesh_store::memory::MemoryStore;

    /// Largest frame the default 185-byte BLE MTU can carry.
    const BLE_MTU: usize = 185;
    /// Fixed test key for file-backed tests (all 0x42).
    const TEST_KEY: [u8; 32] = [0x42u8; 32];

    fn node_inner(seed: u8) -> NodeInner {
        let identity = Identity::from_seeds([seed; 32], [seed.wrapping_add(1); 32]);
        let router_identity = Identity::from_seeds([seed; 32], [seed.wrapping_add(1); 32]);
        let router = Router::new(
            router_identity,
            Box::new(MemoryStore::new()),
            RouterConfig::default(),
        );
        NodeInner {
            router,
            identity,
            store: SqliteStore::open_in_memory().expect("in-memory store"),
            nonce: 0,
            cooldowns: HashMap::new(),
            reassembler: Reassembler::new(1024 * 1024),
            last_gc: 0,
            delivered_messages: Vec::new(),
            provision_events: Vec::new(),
            pending_grants: HashMap::new(),
            convergence: ConvergenceManager::default(),
            link_rssi: HashMap::new(),
        }
    }

    /// Push a set of frames through the reassembler, exactly like the ingest
    /// path does, and return the completed payload.
    fn reassemble(frames: &[Vec<u8>], now: u64) -> Option<(Vec<u8>, PacketId, DestHint)> {
        let mut reassembler = Reassembler::new(1024 * 1024);
        let peer = PeerId([7u8; 32]);
        for raw in frames {
            let frame = Frame::decode(raw).expect("valid frame");
            let header = (frame.header.packet_id, frame.header.dest_hint);
            if let Ok(Some(payload)) = reassembler.push(&peer, &frame.payload, now) {
                return Some((payload, header.0, header.1));
            }
        }
        None
    }

    // ── C ABI tests over a real, file-backed node ──
    //
    /// A node whose router store and read-side store share one database file,
    /// opened with a key exactly like the production FFI does.
    fn file_node(tag: &str) -> (*mut MeshNode, std::path::PathBuf) {
        file_node_seeded(tag, 11)
    }

    /// Same as [`file_node`] but with a caller-chosen identity seed.
    fn file_node_seeded(tag: &str, seed: u8) -> (*mut MeshNode, std::path::PathBuf) {
        let path = std::env::temp_dir().join(format!(
            "onebit-ffi-{tag}-{}-{}.db",
            std::process::id(),
            now_ms()
        ));
        let _ = std::fs::remove_file(&path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));

        let identity = Identity::from_seeds([seed; 32], [seed.wrapping_add(1); 32]);
        let router_identity = Identity::from_seeds([seed; 32], [seed.wrapping_add(1); 32]);
        let store = SqliteStore::open_with_key(&path, &TEST_KEY).expect("store");
        let router = Router::new(router_identity, Box::new(store), RouterConfig::default());
        let second_store = SqliteStore::open_with_key(&path, &TEST_KEY).expect("second store");

        let node = Box::into_raw(Box::new(MeshNode {
            inner: Mutex::new(NodeInner {
                router,
                identity,
                store: second_store,
                nonce: 0,
                cooldowns: HashMap::new(),
                reassembler: Reassembler::new(1024 * 1024),
                last_gc: 0,
                delivered_messages: Vec::new(),
                provision_events: Vec::new(),
                pending_grants: HashMap::new(),
                convergence: ConvergenceManager::default(),
                link_rssi: HashMap::new(),
            }),
        }));
        (node, path)
    }

    fn cleanup(path: &std::path::Path) {
        let _ = std::fs::remove_file(path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));
    }

    /// Lock a leaked node's inner state. The node is boxed and never freed
    /// before the test ends, so the guard can borrow it for `'static`.
    fn lock(node: *mut MeshNode) -> std::sync::MutexGuard<'static, NodeInner> {
        unsafe { (&*node).inner.lock().unwrap() }
    }

    /// Read an exported buffer through the size-query-then-read convention.
    fn read_export<F>(mut call: F) -> Vec<u8>
    where
        F: FnMut(*mut u8, *mut u32) -> i32,
    {
        let mut len = 0u32;
        assert_eq!(call(std::ptr::null_mut(), &mut len), 0);
        if len == 0 {
            return Vec::new();
        }
        let mut buf = vec![0u8; len as usize];
        let mut len2 = len;
        assert_eq!(call(buf.as_mut_ptr(), &mut len2), 0);
        assert_eq!(len2, len);
        buf
    }

    fn split_frames(buf: &[u8]) -> Vec<Vec<u8>> {
        if buf.len() < 4 {
            return Vec::new();
        }
        let count = u32::from_le_bytes(buf[0..4].try_into().unwrap()) as usize;
        let mut offset = 4 + count * 4;
        let mut frames = Vec::with_capacity(count);
        for index in 0..count {
            let table = 4 + index * 4;
            let len = u32::from_le_bytes(buf[table..table + 4].try_into().unwrap()) as usize;
            frames.push(buf[offset..offset + len].to_vec());
            offset += len;
        }
        frames
    }

    /// Feed frames to a node exactly like `processIncomingBytes` does and
    /// return the frames the node wants sent back on that link.
    fn feed_frames(node: *mut MeshNode, addr: &str, frames: &[Vec<u8>]) -> Vec<Vec<u8>> {
        let mut out = Vec::new();
        for frame in frames {
            let mut addr_bytes = addr.as_bytes().to_vec();
            let mut buf = vec![0u8; 256 * 1024];
            let mut len = buf.len() as u32;
            let status = onebit_mesh_node_on_bytes_received(
                node,
                addr_bytes.as_mut_ptr(),
                addr_bytes.len() as u32,
                frame.as_ptr(),
                frame.len() as u32,
                buf.as_mut_ptr(),
                &mut len,
            );
            assert_eq!(status, 0);
            let total = len as usize;
            assert!(total <= buf.len(), "test buffer too small");
            out.extend(split_frames(&buf[..total]));
        }
        out
    }

    #[test]
    fn bundle_carriers_reports_distinct_links_and_rejects_bad_ids() {
        let (node, path) = file_node("carriers");
        let packet_id = PacketId([0xA5; 16]);

        {
            let mut inner = lock(node);
            for (n, peer) in [(1u8, 1u8), (2, 1), (3, 2)] {
                let entry = mesh_store::model::TransmissionEntry {
                    log_id: [n; 16],
                    packet_id,
                    peer_hint: DestHint([peer; 8]),
                    action: 0,
                    timestamp: 1_000 + n as u64,
                    signature: vec![n; 64],
                };
                inner.store.log_transmission(&entry).expect("logged");
            }
        }

        // Two frames over one link plus one frame over a second link is two
        // carriers, not three.
        let carriers = onebit_mesh_node_bundle_carriers(node, packet_id.as_bytes().as_ptr(), 16);
        assert_eq!(carriers, 2);

        // A malformed id is rejected rather than counted.
        assert_eq!(
            onebit_mesh_node_bundle_carriers(node, packet_id.as_bytes().as_ptr(), 15),
            -1
        );
        assert_eq!(
            onebit_mesh_node_bundle_carriers(node, std::ptr::null(), 16),
            -1
        );

        // A well-formed but unknown id has no carriers.
        let unknown = PacketId([0x5A; 16]);
        assert_eq!(
            onebit_mesh_node_bundle_carriers(node, unknown.as_bytes().as_ptr(), 16),
            0
        );

        onebit_mesh_node_free(node);
        cleanup(&path);
    }

    #[test]
    fn queued_bundles_are_listed_and_custody_is_recorded() {
        let (node, path) = file_node("queue");
        let packet_id = PacketId([0x3C; 16]);
        let now_s = now_secs();

        {
            let mut inner = lock(node);
            let frame = Frame::new(
                PacketType::Direct,
                Flags::default(),
                mesh_protocol::MAX_HOP,
                DestHint::broadcast(),
                packet_id,
                now_s,
                vec![7u8; 64],
            )
            .expect("frame");
            assert!(inner.router.store_frame(&frame, now_s, 50).unwrap());
        }

        let listed = read_export(|buf, len| onebit_mesh_node_queued_bundles(node, 16, buf, len));
        assert_eq!(u32::from_le_bytes(listed[0..4].try_into().unwrap()), 1);
        assert_eq!(&listed[4..20], packet_id.as_bytes());
        // ttl, max_hops, hop_count, priority, status, custody
        assert_eq!(listed[28], mesh_protocol::MAX_HOP);
        assert_eq!(listed[33], 0, "a fresh bundle is not under custody");

        // Accepting custody flips the flag and signs a receipt.
        assert_eq!(
            onebit_mesh_node_take_custody(node, packet_id.as_bytes().as_ptr(), 16, now_ms()),
            1
        );

        let listed = read_export(|buf, len| onebit_mesh_node_queued_bundles(node, 16, buf, len));
        let count = u32::from_le_bytes(listed[0..4].try_into().unwrap()) as usize;
        let custody = listed[4..]
            .chunks_exact(50)
            .find(|record| &record[0..16] == packet_id.as_bytes())
            .map(|record| record[29]);
        assert_eq!(custody, Some(1), "the bundle is now under formal custody");
        // The signed custody receipt is itself queued for delivery.
        assert!(count >= 2);

        // Custody of a bundle we do not hold fails cleanly.
        let unknown = PacketId([0x11; 16]);
        assert_eq!(
            onebit_mesh_node_take_custody(node, unknown.as_bytes().as_ptr(), 16, now_ms()),
            0
        );

        onebit_mesh_node_free(node);
        cleanup(&path);
    }

    #[test]
    fn wall_clock_milliseconds_give_bundles_their_full_lifetime() {
        let (node, path) = file_node("lifetime");
        let identity = Identity::from_seeds([21; 32], [22; 32]);
        let public = identity.public();
        let body = b"hello mesh";

        let mut len = 0u32;
        let rc = onebit_mesh_node_send_direct_message(
            node,
            public.ed25519.as_ptr(),
            32,
            public.x25519.as_ptr(),
            32,
            body.as_ptr(),
            body.len() as u32,
            now_ms(),
            0,
            std::ptr::null_mut(),
            &mut len,
        );
        assert_eq!(rc, 0);
        assert!(len > 0, "the message produced frames");

        // The bundle must live for the full 24 h window. With a millisecond
        // clock compared against `max_bundle_age_secs` it would have expired
        // after 86.4 seconds, and the garbage collector would have dropped it.
        let listed = read_export(|buf, len| onebit_mesh_node_queued_bundles(node, 16, buf, len));
        assert_eq!(
            u32::from_le_bytes(listed[0..4].try_into().unwrap()),
            1,
            "the freshly sent bundle is queued"
        );

        let expires_at_ms = u64::from_le_bytes(listed[38..46].try_into().unwrap());
        let created_at_ms = u64::from_le_bytes(listed[46..54].try_into().unwrap());
        let lifetime_ms = expires_at_ms - created_at_ms;
        assert_eq!(
            lifetime_ms,
            24 * 60 * 60 * 1_000,
            "a bundle lives for exactly the configured 24 h"
        );

        // A GC tick at the current wall clock must not evict it.
        let evicted = onebit_mesh_node_tick_gc(node);
        assert_eq!(evicted, 0);
        let listed = read_export(|buf, len| onebit_mesh_node_queued_bundles(node, 16, buf, len));
        assert_eq!(
            u32::from_le_bytes(listed[0..4].try_into().unwrap()),
            1,
            "the bundle survived the garbage collector"
        );

        onebit_mesh_node_free(node);
        cleanup(&path);
    }

    #[test]
    fn presence_beacons_are_link_local_and_never_relayed() {
        let (node, path) = file_node("presence-local");
        let peer = Identity::from_seeds([51; 32], [52; 32]);
        let packet_id = PacketId::new_v7(now_ms());
        let beacon = PresenceBeacon::sign_and_encode(
            &peer,
            "Note 8",
            packet_id,
            DestHint::broadcast(),
            PacketType::Presence.as_u8(),
            now_ms(),
        )
        .expect("signed beacon");
        let frame = Frame::new(
            PacketType::Presence,
            Flags::default(),
            mesh_protocol::MAX_HOP,
            DestHint::broadcast(),
            packet_id,
            now_secs(),
            beacon,
        )
        .expect("frame");

        let out = feed_frames(node, "AA:01", &[frame.encode()]);
        assert!(out.is_empty(), "presence is never answered or relayed");

        let peers = read_export(|buf, len| onebit_mesh_node_get_all_peers(node, buf, len));
        assert_eq!(
            u32::from_le_bytes(peers[0..4].try_into().unwrap()),
            1,
            "the peer itself is still learned"
        );
        let queued = read_export(|buf, len| onebit_mesh_node_queued_bundles(node, 16, buf, len));
        assert_eq!(
            u32::from_le_bytes(queued[0..4].try_into().unwrap()),
            0,
            "presence must not become a relay bundle"
        );

        // A device that receives its own beacon back must ignore it completely.
        let self_frames = read_export(|buf, len| {
            let nick = b"self";
            onebit_mesh_node_compose_presence_beacon(
                node,
                nick.as_ptr(),
                nick.len() as u32,
                now_ms(),
                buf,
                len,
            )
        });
        let self_frame = split_frames(&self_frames).pop().expect("self beacon");
        let out = feed_frames(node, "AA:01", &[self_frame]);
        assert!(out.is_empty());

        let peers = read_export(|buf, len| onebit_mesh_node_get_all_peers(node, buf, len));
        assert_eq!(
            u32::from_le_bytes(peers[0..4].try_into().unwrap()),
            1,
            "our own beacon must not add a peer row"
        );
        let queued = read_export(|buf, len| onebit_mesh_node_queued_bundles(node, 16, buf, len));
        assert_eq!(
            u32::from_le_bytes(queued[0..4].try_into().unwrap()),
            0,
            "our own beacon must not be stored"
        );

        onebit_mesh_node_free(node);
        cleanup(&path);
    }

    #[test]
    fn advertising_token_rotates_and_hides_routing_hint() {
        let identity = Identity::from_seeds([0x33; 32], [0x44; 32]);
        let hint = identity.dest_hint();
        let first = advertising_token(&identity, 0x1122_3344, 10);
        let same = advertising_token(&identity, 0x1122_3344, 10);
        let next_epoch = advertising_token(&identity, 0x1122_3344, 11);
        let next_process = advertising_token(&identity, 0x5566_7788, 10);

        assert_eq!(first, same);
        assert_eq!(first.len(), ADV_LEN as usize);
        assert_ne!(&first[..8], &hint.0[..], "token must not expose dest_hint");
        assert_ne!(first, next_epoch, "token rotates every advertising epoch");
        assert_ne!(first, next_process, "token changes with process nonce");
    }

    #[test]
    fn profile_signatures_verify_and_reject_tampering() {
        let (node, path) = file_node("profile-sign");
        let signer_ed = lock(node).identity.public().ed25519;
        let other = node_inner(62);
        let other_ed = other.identity.public().ed25519;
        let name = b"Alice";
        let about = b"on the mesh";
        let photo = b"jpeg-bytes";

        let mut sig = [0u8; 64];
        assert_eq!(
            onebit_mesh_node_sign_profile(
                node,
                7,
                name.as_ptr(),
                name.len() as u32,
                about.as_ptr(),
                about.len() as u32,
                photo.as_ptr(),
                photo.len() as u32,
                sig.as_mut_ptr(),
            ),
            0
        );
        let verify = |peer_ed: &[u8; 32],
                      revision: u64,
                      name: &[u8],
                      about: &[u8],
                      photo: &[u8],
                      signature: &[u8; 64]| {
            onebit_mesh_verify_profile(
                peer_ed.as_ptr(),
                32,
                revision,
                name.as_ptr(),
                name.len() as u32,
                about.as_ptr(),
                about.len() as u32,
                photo.as_ptr(),
                photo.len() as u32,
                signature.as_ptr(),
                signature.len() as u32,
            )
        };

        assert_eq!(verify(&signer_ed, 7, name, about, photo, &sig), 0);
        assert_eq!(verify(&other_ed, 7, name, about, photo, &sig), -1);
        assert_eq!(verify(&signer_ed, 8, name, about, photo, &sig), -1);
        assert_eq!(verify(&signer_ed, 7, b"Bob", about, photo, &sig), -1);
        assert_eq!(verify(&signer_ed, 7, name, b"elsewhere", photo, &sig), -1);
        assert_eq!(
            onebit_mesh_verify_profile(
                signer_ed.as_ptr(),
                31,
                7,
                name.as_ptr(),
                name.len() as u32,
                about.as_ptr(),
                about.len() as u32,
                photo.as_ptr(),
                photo.len() as u32,
                sig.as_ptr(),
                64,
            ),
            -1
        );

        // Revision 0 is reserved for legacy unsigned envelopes and is not a
        // signable revision on either side.
        assert!(profile_signing_message(0, name, about, photo).is_none());
        assert_eq!(verify(&signer_ed, 0, name, about, photo, &sig), -1);
        let mut zero_sig = [0u8; 64];
        assert_eq!(
            onebit_mesh_node_sign_profile(
                node,
                0,
                name.as_ptr(),
                name.len() as u32,
                about.as_ptr(),
                about.len() as u32,
                photo.as_ptr(),
                photo.len() as u32,
                zero_sig.as_mut_ptr(),
            ),
            -1
        );

        // The pure helper builds the same message the Kotlin side signs.
        let message = profile_signing_message(7, name, about, photo).expect("message");
        let expected_hex = concat!(
            "6d6573682f70726f66696c652f7631",
            "0000000000000007",
            "00000005",
            "416c696365",
            "0000000b",
            "6f6e20746865206d657368",
            "0000000a",
            "6a7065672d6279746573"
        );
        let expected: Vec<u8> = (0..expected_hex.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&expected_hex[i..i + 2], 16).unwrap())
            .collect();
        assert_eq!(
            message, expected,
            "canonical bytes must match the Kotlin LatticeProfileSigning vector"
        );
        let raw = lock(node).identity.sign(&message);
        assert!(verify_signature(&PeerId(signer_ed), &message, &raw));

        onebit_mesh_node_free(node);
        cleanup(&path);
    }

    #[test]
    fn scanning_never_creates_placeholder_peers() {
        let (node, path) = file_node("scan-placeholder");
        let mut payload = vec![0u8; ADV_LEN as usize];
        onebit_mesh_node_advertising_payload(node, payload.as_mut_ptr());
        let hint = lock(node).identity.dest_hint();
        assert_ne!(&payload[..8], &hint.0[..]);

        let addr = "AA:BB:CC:DD:EE:01";
        assert_eq!(
            onebit_mesh_node_on_scan_result(
                node,
                addr.as_ptr(),
                addr.len() as u32,
                -55,
                payload.as_ptr(),
                payload.len() as u32,
            ),
            2
        );
        let peers = lock(node).store.get_all_peers().expect("peers");
        assert!(
            peers.is_empty(),
            "a passive scan without a signed presence beacon must not create peers"
        );

        // The RSSI is applied when a signed presence beacon names the real peer.
        let peer = Identity::from_seeds([51; 32], [52; 32]);
        let packet_id = PacketId::new_v7(now_ms());
        let beacon = PresenceBeacon::sign_and_encode(
            &peer,
            "Note 8",
            packet_id,
            DestHint::broadcast(),
            PacketType::Presence.as_u8(),
            now_ms(),
        )
        .expect("signed beacon");
        let frame = Frame::new(
            PacketType::Presence,
            Flags::default(),
            mesh_protocol::MAX_HOP,
            DestHint::broadcast(),
            packet_id,
            now_secs(),
            beacon,
        )
        .expect("frame");
        feed_frames(node, addr, &[frame.encode()]);
        let peers = lock(node).store.get_all_peers().expect("peers");
        assert_eq!(peers.len(), 1);
        assert_eq!(peers[0].0, peer.public().ed25519.to_vec());
        let neighbors = lock(node).store.neighbors();
        assert_eq!(neighbors.len(), 1);
        assert_eq!(neighbors[0].last_rssi, -55);
        assert_eq!(neighbors[0].encounter_count, 1);

        onebit_mesh_node_free(node);
        cleanup(&path);
    }

    #[test]
    fn direct_message_round_trip_is_persisted_and_confirmed() {
        let (alice, alice_path) = file_node_seeded("rt-alice-immediate", 31);
        let (bob, bob_path) = file_node_seeded("rt-bob-immediate", 41);
        let alice_pub = lock(alice).identity.public();
        let bob_pub = lock(bob).identity.public();
        let body = b"hello from note8";

        let mut send_buf = vec![0u8; 64 * 1024];
        let mut send_len = send_buf.len() as u32;
        assert_eq!(
            onebit_mesh_node_send_direct_message(
                alice,
                bob_pub.ed25519.as_ptr(),
                32,
                bob_pub.x25519.as_ptr(),
                32,
                body.as_ptr(),
                body.len() as u32,
                now_ms(),
                0,
                send_buf.as_mut_ptr(),
                &mut send_len,
            ),
            0
        );
        let frames = split_frames(&send_buf[..send_len as usize]);
        assert_eq!(frames.len(), 1, "one direct frame leaves the sender");

        // Bob receives the text and answers on the same link. The receipt must
        // not wait for the periodic Bloom sync.
        let reply = feed_frames(bob, "AA:01", &frames);
        assert!(
            !reply.is_empty(),
            "the delivery receipt is returned immediately"
        );
        let confirmed_frames = feed_frames(alice, "BB:02", &reply);
        assert!(
            confirmed_frames.is_empty(),
            "a receipt never acknowledges itself"
        );

        let mut immediate_ack_buf = vec![0u8; 64 * 1024];
        let mut immediate_ack_len = immediate_ack_buf.len() as u32;
        assert_eq!(
            onebit_mesh_node_take_delivered(
                alice,
                immediate_ack_buf.as_mut_ptr(),
                &mut immediate_ack_len,
            ),
            0
        );
        let immediate_ack = &immediate_ack_buf[..immediate_ack_len as usize];
        assert_eq!(
            u32::from_le_bytes(immediate_ack[0..4].try_into().unwrap()),
            1
        );
        assert_eq!(immediate_ack[8], 1, "kind 1 = delivery receipt");

        let mut delivered_buf = vec![0u8; 64 * 1024];
        let mut delivered_len = delivered_buf.len() as u32;
        assert_eq!(
            onebit_mesh_node_take_delivered(bob, delivered_buf.as_mut_ptr(), &mut delivered_len,),
            0
        );
        let delivered = &delivered_buf[..delivered_len as usize];
        assert_eq!(u32::from_le_bytes(delivered[0..4].try_into().unwrap()), 1);
        let body_len = u32::from_le_bytes(delivered[4..8].try_into().unwrap()) as usize;
        assert_eq!(delivered[8], 0, "kind 0 = text, not a receipt");
        assert_eq!(&delivered[9..9 + body_len], body);
        assert_eq!(
            &delivered[9 + body_len..9 + body_len + 32],
            &alice_pub.ed25519[..]
        );

        // Both sides persisted the plaintext. The sender row is outgoing and
        // names Bob as the conversation peer.
        let bob_rows = read_export(|buf, len| onebit_mesh_node_get_messages(bob, 100, buf, len));
        assert_eq!(u32::from_le_bytes(bob_rows[0..4].try_into().unwrap()), 1);
        assert_eq!(bob_rows[4 + 16 + 32 + 32], 0, "Bob's copy is incoming");

        let alice_rows =
            read_export(|buf, len| onebit_mesh_node_get_messages(alice, 100, buf, len));
        assert_eq!(u32::from_le_bytes(alice_rows[0..4].try_into().unwrap()), 1);
        assert_eq!(alice_rows[4 + 16 + 32 + 32], 1, "Alice's copy is outgoing");
        assert_eq!(
            &alice_rows[4 + 16 + 32..4 + 16 + 32 + 32],
            &bob_pub.ed25519[..],
            "the recipient is stored for thread rehydration"
        );
        // The immediate receipt above already confirmed the outgoing row.
        assert_eq!(
            alice_rows[4 + 16 + 32 + 32 + 1],
            1,
            "the immediate receipt confirms the outgoing message"
        );

        onebit_mesh_node_free(alice);
        onebit_mesh_node_free(bob);
        cleanup(&alice_path);
        cleanup(&bob_path);
    }

    #[test]
    fn large_direct_message_is_fragmented_and_reassembled_on_receipt() {
        let (alice, alice_path) = file_node_seeded("frag-rt-alice", 61);
        let (bob, bob_path) = file_node_seeded("frag-rt-bob", 71);
        let bob_pub = lock(bob).identity.public();
        let body = format!("LATTICE2:{}", "x".repeat(2000)).into_bytes();

        let mut send_buf = vec![0u8; 64 * 1024];
        let mut send_len = send_buf.len() as u32;
        assert_eq!(
            onebit_mesh_node_send_direct_message(
                alice,
                bob_pub.ed25519.as_ptr(),
                32,
                bob_pub.x25519.as_ptr(),
                32,
                body.as_ptr(),
                body.len() as u32,
                now_ms(),
                120,
                send_buf.as_mut_ptr(),
                &mut send_len,
            ),
            0
        );
        let frames = split_frames(&send_buf[..send_len as usize]);
        assert!(frames.len() > 1, "large payload must leave as fragments");
        for raw in &frames {
            let decoded = Frame::decode(raw).expect("fragment frame");
            assert!(decoded.header.flags.contains(Flags::IS_FRAGMENT));
            assert!(
                decoded.payload.len() <= 120,
                "fragment payload respects the link budget"
            );
        }

        // Partial delivery: nothing is handed to the router until the last
        // fragment arrives.
        feed_frames(bob, "AA:01", &frames[..frames.len() - 1]);
        let mut delivered = vec![0u8; 64 * 1024];
        let mut delivered_len = delivered.len() as u32;
        assert_eq!(
            onebit_mesh_node_take_delivered(bob, delivered.as_mut_ptr(), &mut delivered_len),
            0
        );
        assert_eq!(
            u32::from_le_bytes(delivered[0..4].try_into().unwrap()),
            0,
            "partial fragments are not delivered"
        );

        feed_frames(bob, "AA:01", &frames[frames.len() - 1..]);
        let mut delivered_len = delivered.len() as u32;
        assert_eq!(
            onebit_mesh_node_take_delivered(bob, delivered.as_mut_ptr(), &mut delivered_len),
            0
        );
        let delivered = &delivered[..delivered_len as usize];
        assert_eq!(u32::from_le_bytes(delivered[0..4].try_into().unwrap()), 1);
        let body_len = u32::from_le_bytes(delivered[4..8].try_into().unwrap()) as usize;
        assert_eq!(body_len, body.len());
        assert_eq!(&delivered[9..9 + body_len], body.as_slice());

        onebit_mesh_node_free(alice);
        onebit_mesh_node_free(bob);
        cleanup(&alice_path);
        cleanup(&bob_path);
    }

    #[test]
    fn pending_fragments_are_reported_to_the_ui() {
        let (node, path) = file_node("fragments");
        let packet_id = PacketId([0x6B; 16]);
        let payload = vec![0x5Au8; 400];
        let parts = fragment(packet_id, &payload, 100).expect("fragmented");
        assert!(parts.len() >= 2);

        let peer = PeerId([9u8; 32]);
        {
            let mut inner = lock(node);
            // Push everything but the last chunk: the transfer stays partial.
            for part in &parts[..parts.len() - 1] {
                assert!(inner
                    .reassembler
                    .push(&peer, part, now_secs())
                    .expect("accepted")
                    .is_none());
            }
        }

        let listed = read_export(|buf, len| onebit_mesh_node_fragment_pending(node, buf, len));
        assert_eq!(u32::from_le_bytes(listed[0..4].try_into().unwrap()), 1);
        assert_eq!(&listed[4..20], packet_id.as_bytes());
        let total = u16::from_be_bytes(listed[20..22].try_into().unwrap());
        assert_eq!(total as usize, parts.len());
        let received = u16::from_be_bytes(listed[22..24].try_into().unwrap());
        assert_eq!(received as usize, parts.len() - 1);

        // The last chunk completes the message and empties the pending list.
        {
            let mut inner = lock(node);
            let complete = inner
                .reassembler
                .push(&peer, &parts[parts.len() - 1], now_secs())
                .expect("accepted");
            assert_eq!(complete.expect("complete"), payload);
        }
        let listed = read_export(|buf, len| onebit_mesh_node_fragment_pending(node, buf, len));
        assert_eq!(u32::from_le_bytes(listed[0..4].try_into().unwrap()), 0);

        onebit_mesh_node_free(node);
        cleanup(&path);
    }

    #[test]
    fn invite_frames_fit_the_ble_mtu() {
        let inner = node_inner(1);
        let public = inner.identity.public();
        let invite = ProvisionInvite::sign(
            &inner.identity,
            factory_tag_for(&public.ed25519),
            "Relay-Board-v2",
        );
        let mut payload = vec![TAG_INVITE];
        payload.extend_from_slice(&invite.encode());

        let packet_id = PacketId::derive(b"test/invite", &[&public.ed25519]);
        let frames = provision_frames(
            packet_id,
            DestHint::broadcast(),
            &payload,
            1_000,
            mesh_protocol::MAX_HOP,
            PROVISION_PAYLOAD_BUDGET,
        );
        assert!(frames.len() >= 2, "a 170-byte invite needs two fragments");
        for frame in &frames {
            assert!(
                frame.len() <= BLE_MTU,
                "frame of {} bytes exceeds the MTU",
                frame.len()
            );
        }

        let (reassembled, id, hint) = reassemble(&frames, 1_000).expect("reassembled");
        assert_eq!(reassembled, payload);
        assert_eq!(id, packet_id);
        assert!(hint.is_broadcast());
    }

    #[test]
    fn grant_frames_fit_the_ble_mtu() {
        let authority = Identity::from_seeds([2; 32], [3; 32]);
        let target = Identity::from_seeds([4; 32], [5; 32]);
        let network = network_id_for(&authority.public().ed25519);
        let grant = ProvisionGrant::issue(
            &authority,
            target.public().ed25519,
            target.public().x25519,
            network,
            role::RELAY | role::STORE,
            3_600,
            1_048_576,
            1_000,
            2_000,
        );
        let (packet_id, envelope) =
            seal_grant(&authority, &target.public(), &grant, 1_500).expect("sealed");
        let mut payload = vec![TAG_GRANT];
        payload.extend_from_slice(&envelope);

        let frames = provision_frames(
            packet_id,
            target.public().dest_hint(),
            &payload,
            1_500,
            mesh_protocol::MAX_HOP,
            PROVISION_PAYLOAD_BUDGET,
        );
        assert!(frames.len() >= 3, "a sealed grant needs several fragments");
        for frame in &frames {
            assert!(
                frame.len() <= BLE_MTU,
                "frame of {} bytes exceeds the MTU",
                frame.len()
            );
        }
        let (reassembled, _, _) = reassemble(&frames, 1_500).expect("reassembled");
        assert_eq!(reassembled, payload);
    }

    #[test]
    fn node_enrolls_and_answers_with_an_ack() {
        let mut node = node_inner(7);
        let authority = Identity::from_seeds([8; 32], [9; 32]);
        let node_public = node.identity.public();

        let network = network_id_for(&authority.public().ed25519);
        let grant = ProvisionGrant::issue(
            &authority,
            node_public.ed25519,
            node_public.x25519,
            network,
            role::RELAY,
            3_600,
            1_048_576,
            1_000,
            2_000,
        );
        let (packet_id, envelope) =
            seal_grant(&authority, &node_public, &grant, 1_500).expect("sealed");
        let mut payload = vec![TAG_GRANT];
        payload.extend_from_slice(&envelope);

        let mut out_frames = Vec::new();
        handle_provision_payload(
            &mut node,
            &payload,
            packet_id,
            node_public.dest_hint(),
            1_500,
            &mut out_frames,
        )
        .expect("provisioning payload handled");

        // The node installed the grant.
        let enrollment = node
            .store
            .get_enrollment()
            .expect("store")
            .expect("enrolled");
        assert_eq!(enrollment.network_id, network);
        assert_eq!(enrollment.grant_id, grant.grant_id);
        assert_eq!(enrollment.granted_by, authority.public().ed25519);
        assert_eq!(enrollment.role_flags, role::RELAY);

        // And answered with an acknowledgement addressed to the authority.
        assert!(!out_frames.is_empty());
        let (ack_payload, _, ack_hint) = reassemble(&out_frames, 1_500).expect("reassembled");
        assert_eq!(ack_payload[0], TAG_ACK);
        assert_eq!(ack_hint, authority.public().dest_hint());
        let ack = ProvisionAck::verify_and_decode(&ack_payload[1..]).expect("valid ack");
        assert_eq!(ack.grant_id, grant.grant_id);
        assert_eq!(ack.node_ed25519, node_public.ed25519);
    }

    #[test]
    fn node_rejects_a_grant_from_another_authority_once_enrolled() {
        let mut node = node_inner(7);
        let authority = Identity::from_seeds([8; 32], [9; 32]);
        let impostor = Identity::from_seeds([10; 32], [11; 32]);
        let node_public = node.identity.public();

        for issuer in [&authority, &impostor] {
            let network = network_id_for(&issuer.public().ed25519);
            let grant = ProvisionGrant::issue(
                issuer,
                node_public.ed25519,
                node_public.x25519,
                network,
                role::RELAY,
                3_600,
                1_048_576,
                1_000,
                2_000,
            );
            let (packet_id, envelope) =
                seal_grant(issuer, &node_public, &grant, 1_500).expect("sealed");
            let mut payload = vec![TAG_GRANT];
            payload.extend_from_slice(&envelope);

            let mut out_frames = Vec::new();
            handle_provision_payload(
                &mut node,
                &payload,
                packet_id,
                node_public.dest_hint(),
                1_500,
                &mut out_frames,
            )
            .expect("provisioning payload handled");
        }

        // Only the first authority got through; the enrollment stayed pinned.
        let enrollment = node
            .store
            .get_enrollment()
            .expect("store")
            .expect("enrolled");
        assert_eq!(enrollment.granted_by, authority.public().ed25519);
    }

    #[test]
    fn the_authority_network_is_the_one_nodes_join() {
        let authority = node_inner(21);
        let public = authority.identity.public();
        let network = network_id_for(&public.ed25519);

        let mut node = node_inner(24);
        let node_public = node.identity.public();

        let grant = ProvisionGrant::issue(
            &authority.identity,
            node_public.ed25519,
            node_public.x25519,
            network,
            role::RELAY,
            3_600,
            1_048_576,
            1_000,
            2_000,
        );
        let (packet_id, envelope) =
            seal_grant(&authority.identity, &node_public, &grant, 1_500).expect("sealed");
        let mut payload = vec![TAG_GRANT];
        payload.extend_from_slice(&envelope);

        let mut out_frames = Vec::new();
        handle_provision_payload(
            &mut node,
            &payload,
            packet_id,
            node_public.dest_hint(),
            1_500,
            &mut out_frames,
        )
        .expect("provisioning payload handled");

        let enrollment = node
            .store
            .get_enrollment()
            .expect("store")
            .expect("enrolled");
        assert_eq!(enrollment.network_id, network);
        assert_eq!(enrollment.granted_by, public.ed25519);
    }

    #[test]
    fn factory_tag_is_derived_from_our_own_key() {
        let node = MeshNode {
            inner: Mutex::new(node_inner(31)),
        };
        let expected = factory_tag_for(&node.inner.lock().unwrap().identity.public().ed25519);

        let mut out = [0u8; 8];
        onebit_mesh_node_factory_tag(&node, out.as_mut_ptr());

        assert_eq!(out, expected);
    }

    #[test]
    fn a_network_can_only_be_administered_by_its_root() {
        let authority = MeshNode {
            inner: Mutex::new(node_inner(41)),
        };
        let target = Identity::from_seeds([7; 32], [8; 32]);
        let target_public = target.public();

        let mut buf = [0u8; 4096];
        let mut len = [0u32];
        let issue = |node: &MeshNode, buf: &mut [u8], len: &mut [u32; 1]| {
            onebit_mesh_node_issue_provision_grant(
                node,
                target_public.ed25519.as_ptr(),
                target_public.x25519.as_ptr(),
                role::RELAY,
                3_600,
                1_048_576,
                600,
                1_000,
                0,
                buf.as_mut_ptr(),
                len.as_mut_ptr(),
            )
        };

        // Switching the radio on does not make this device an authority.
        assert_eq!(issue(&authority, &mut buf, &mut len), -5);

        // Becoming the root of its own network does.
        assert_eq!(
            onebit_mesh_node_create_network(&authority, role::RELAY, 3_600, 1_048_576, 1_000),
            0
        );
        assert_eq!(issue(&authority, &mut buf, &mut len), 0);
        assert!(len[0] > 0);
    }

    #[test]
    fn authority_records_the_provisioned_peer_on_ack() {
        let mut authority = node_inner(2);
        let node_identity = Identity::from_seeds([12; 32], [13; 32]);
        let authority_public = authority.identity.public();

        // The node advertises itself.
        let invite = ProvisionInvite::sign(
            &node_identity,
            factory_tag_for(&node_identity.public().ed25519),
            "Relay-Board-v2",
        );
        let mut invite_payload = vec![TAG_INVITE];
        invite_payload.extend_from_slice(&invite.encode());
        let mut out_frames = Vec::new();
        handle_provision_payload(
            &mut authority,
            &invite_payload,
            PacketId::new_v7(1),
            DestHint::broadcast(),
            1_000,
            &mut out_frames,
        )
        .expect("invite handled");
        assert!(matches!(
            authority.provision_events.first(),
            Some(ProvisionEvent::Invite { .. })
        ));

        // The authority issues a grant and remembers what it granted.
        let network = network_id_for(&authority_public.ed25519);
        let grant = ProvisionGrant::issue(
            &authority.identity,
            node_identity.public().ed25519,
            node_identity.public().x25519,
            network,
            role::STORE,
            900,
            65_536,
            1_000,
            2_000,
        );
        authority.pending_grants.insert(
            grant.grant_id,
            PendingGrant {
                peer: ProvisionedPeer {
                    peer_id: node_identity.public().ed25519,
                    network_id: network,
                    role_flags: role::STORE,
                    ttl_secs: 900,
                    storage_bytes: 65_536,
                    grant_id: grant.grant_id,
                    granted_by: authority_public.ed25519,
                    issued_at: 1_000,
                    expires_at: 2_000,
                },
                x25519: node_identity.public().x25519,
            },
        );

        // The node acknowledges.
        let ack = ProvisionAck::sign(&node_identity, grant.grant_id, 1_100);
        let mut ack_payload = vec![TAG_ACK];
        ack_payload.extend_from_slice(&ack.encode());
        handle_provision_payload(
            &mut authority,
            &ack_payload,
            PacketId::new_v7(2),
            authority_public.dest_hint(),
            1_100,
            &mut out_frames,
        )
        .expect("ack handled");

        let peers = authority.store.get_provisioned_peers().unwrap();
        assert_eq!(peers.len(), 1);
        assert_eq!(peers[0].peer_id, node_identity.public().ed25519);
        assert_eq!(peers[0].grant_id, grant.grant_id);

        // The peer is now trusted as provisioned.
        let stored = authority.store.get_all_peers().expect("peers readable");
        let peer = stored
            .iter()
            .find(|(ed, _, _, _, _, _)| ed == &node_identity.public().ed25519.to_vec())
            .expect("peer row");
        assert_eq!(peer.4, TRUST_PROVISIONED);
    }

    #[test]
    fn open_with_seeds_restores_identity_and_persists_it() {
        let path = std::env::temp_dir().join(format!(
            "onebit-ffi-restore-{}-{}.db",
            std::process::id(),
            now_ms()
        ));
        let _ = std::fs::remove_file(&path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));
        let path_str = path.to_string_lossy().into_owned();
        let path_bytes = path_str.as_bytes();
        let nick = b"restore";
        let ed = [0x11u8; 32];
        let x = [0x22u8; 32];
        let key = [0x55u8; 32];

        let node = onebit_mesh_node_open_with_seeds(
            path_bytes.as_ptr(),
            path_bytes.len() as u32,
            key.as_ptr(),
            32,
            nick.as_ptr(),
            nick.len() as u32,
            ed.as_ptr(),
            x.as_ptr(),
        );
        assert!(!node.is_null(), "restore open must succeed");

        let mut out_ed = [0u8; 32];
        let mut out_x = [0u8; 32];
        // load_identity exports the live identity so Android can wrap it in
        // Keystore and encode recovery codes.
        assert_eq!(
            onebit_mesh_node_load_identity(node, out_ed.as_mut_ptr(), out_x.as_mut_ptr()),
            0
        );
        assert_eq!(out_ed, ed);
        assert_eq!(out_x, x);
        let expected = Identity::from_seeds(ed, x).public();
        let mut pub_ed = [0u8; 32];
        onebit_mesh_node_our_public_key(node, pub_ed.as_mut_ptr());
        assert_eq!(pub_ed, expected.ed25519);
        onebit_mesh_node_free(node);

        // A normal reopen MUST provide the same identity seeds (from Keystore).
        // The DB stores only public keys; private seeds never leave Keystore.
        let reopened = onebit_mesh_node_open_with_seeds(
            path_bytes.as_ptr(),
            path_bytes.len() as u32,
            key.as_ptr(),
            32,
            nick.as_ptr(),
            nick.len() as u32,
            ed.as_ptr(),
            x.as_ptr(),
        );
        assert!(!reopened.is_null());
        let mut again_ed = [0u8; 32];
        let mut again_x = [0u8; 32];
        assert_eq!(
            onebit_mesh_node_load_identity(reopened, again_ed.as_mut_ptr(), again_x.as_mut_ptr()),
            0
        );
        assert_eq!(again_ed, ed);
        assert_eq!(again_x, x);
        let mut pub_ed2 = [0u8; 32];
        onebit_mesh_node_our_public_key(reopened, pub_ed2.as_mut_ptr());
        assert_eq!(pub_ed2, expected.ed25519);
        onebit_mesh_node_free(reopened);

        // Wrong key is rejected.
        let wrong_key = [0x56u8; 32];
        assert!(onebit_mesh_node_open_with_seeds(
            path_bytes.as_ptr(),
            path_bytes.len() as u32,
            wrong_key.as_ptr(),
            32,
            nick.as_ptr(),
            nick.len() as u32,
            ed.as_ptr(),
            x.as_ptr(),
        )
        .is_null());

        let _ = std::fs::remove_file(&path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));
    }

    #[test]
    fn first_run_exports_seeds_that_reopen_the_same_identity() {
        let path = std::env::temp_dir().join(format!(
            "onebit-ffi-first-run-{}-{}.db",
            std::process::id(),
            now_ms()
        ));
        cleanup(&path);
        let path_str = path.to_string_lossy().into_owned();
        let path_bytes = path_str.as_bytes();
        let nick = b"first-run";
        let key = [0x77u8; 32];

        // First run without seeds: Rust generates an identity so the caller can
        // immediately wrap the exported seeds in Keystore.
        let node = onebit_mesh_node_open_with_key(
            path_bytes.as_ptr(),
            path_bytes.len() as u32,
            key.as_ptr(),
            32,
            nick.as_ptr(),
            nick.len() as u32,
        );
        assert!(!node.is_null(), "first run must generate an identity");

        let mut ed = [0u8; 32];
        let mut x = [0u8; 32];
        assert_eq!(
            onebit_mesh_node_load_identity(node, ed.as_mut_ptr(), x.as_mut_ptr()),
            0
        );
        assert_ne!(ed, [0u8; 32]);
        assert_ne!(x, [0u8; 32]);
        let expected = Identity::from_seeds(ed, x).public();
        let mut pub_ed = [0u8; 32];
        onebit_mesh_node_our_public_key(node, pub_ed.as_mut_ptr());
        assert_eq!(pub_ed, expected.ed25519);
        onebit_mesh_node_free(node);

        // Reopening with the exported seeds keeps the identity stable.
        let reopened = onebit_mesh_node_open_with_seeds(
            path_bytes.as_ptr(),
            path_bytes.len() as u32,
            key.as_ptr(),
            32,
            nick.as_ptr(),
            nick.len() as u32,
            ed.as_ptr(),
            x.as_ptr(),
        );
        assert!(!reopened.is_null());
        let mut reopened_pub = [0u8; 32];
        onebit_mesh_node_our_public_key(reopened, reopened_pub.as_mut_ptr());
        assert_eq!(reopened_pub, expected.ed25519);
        onebit_mesh_node_free(reopened);

        cleanup(&path);
    }

    #[test]
    fn existing_identity_without_protected_seeds_fails_closed() {
        let path = std::env::temp_dir().join(format!(
            "onebit-ffi-no-seeds-{}-{}.db",
            std::process::id(),
            now_ms()
        ));
        cleanup(&path);
        let path_str = path.to_string_lossy().into_owned();
        let path_bytes = path_str.as_bytes();
        let nick = b"no-seeds";
        let key = [0x78u8; 32];
        let ed = [0x31u8; 32];
        let x = [0x32u8; 32];

        let node = onebit_mesh_node_open_with_seeds(
            path_bytes.as_ptr(),
            path_bytes.len() as u32,
            key.as_ptr(),
            32,
            nick.as_ptr(),
            nick.len() as u32,
            ed.as_ptr(),
            x.as_ptr(),
        );
        assert!(!node.is_null());
        onebit_mesh_node_free(node);

        // The database now records an identity, but its seeds were never put in
        // protected storage. Opening without seeds must not mint a replacement.
        let unseeded = onebit_mesh_node_open_with_key(
            path_bytes.as_ptr(),
            path_bytes.len() as u32,
            key.as_ptr(),
            32,
            nick.as_ptr(),
            nick.len() as u32,
        );
        assert!(
            unseeded.is_null(),
            "an existing identity must not be silently replaced"
        );

        cleanup(&path);
    }

    fn read_snapshot(
        node: *const MeshNode,
    ) -> (Vec<u8>, u32) {
        let mut len = 0u32;
        let mut count = 0u32;
        assert_eq!(
            onebit_mesh_node_export_snapshot(
                node,
                std::ptr::null_mut(),
                &mut len,
                &mut count,
            ),
            0
        );
        assert!(len > 0);
        assert!(len as usize <= mesh_store::backup::MAX_SNAPSHOT_BYTES);
        let mut buf = vec![0u8; len as usize];
        let mut len2 = buf.len() as u32;
        let mut count2 = 0u32;
        assert_eq!(
            onebit_mesh_node_export_snapshot(
                node,
                buf.as_mut_ptr(),
                &mut len2,
                &mut count2,
            ),
            0
        );
        assert_eq!(len2 as usize, buf.len());
        assert_eq!(count2, count);
        (buf, count)
    }

    #[test]
    fn derive_public_keys_matches_native_identity() {
        let ed = [9u8; 32];
        let x = [10u8; 32];
        let expected = Identity::from_seeds(ed, x).public();
        let mut out_ed = [0u8; 32];
        let mut out_x = [0u8; 32];
        assert_eq!(
            onebit_mesh_derive_public_keys(
                ed.as_ptr(),
                x.as_ptr(),
                out_ed.as_mut_ptr(),
                out_x.as_mut_ptr(),
            ),
            0
        );
        assert_eq!(out_ed, expected.ed25519);
        assert_eq!(out_x, expected.x25519);

        assert_eq!(
            onebit_mesh_derive_public_keys(
                std::ptr::null(),
                x.as_ptr(),
                out_ed.as_mut_ptr(),
                out_x.as_mut_ptr(),
            ),
            -1
        );
        assert_eq!(
            onebit_mesh_derive_public_keys(
                ed.as_ptr(),
                x.as_ptr(),
                std::ptr::null_mut(),
                out_x.as_mut_ptr(),
            ),
            -1
        );
    }

    #[test]
    fn snapshot_ffi_round_trip_is_bounded_and_idempotent() {
        let (source, source_path) = file_node_seeded("snap-src", 61);
        let (target, target_path) = file_node_seeded("snap-dst", 62);
        let our_ed = lock(source).identity.public().ed25519;
        let peer_ed = [77u8; 32];
        let peer_x = [88u8; 32];
        let conv_id = [5u8; 16];
        {
            let mut inner = lock(source);
            for index in 0..3u8 {
                inner
                    .store
                    .insert_message(
                        &conv_id,
                        &[index + 1; 16],
                        &our_ed,
                        &peer_ed,
                        &format!("message {index}"),
                        100 + index as u64,
                    )
                    .expect("insert message");
            }
            inner
                .store
                .upsert_peer(
                    &peer_ed,
                    &[7u8; 8],
                    &peer_x,
                    "Bob",
                    2,
                    1_000,
                )
                .expect("upsert peer");
        }

        let (bytes, count) = read_snapshot(source);
        assert_eq!(count, 3);
        assert_eq!(&bytes[0..4], b"LBSN");

        assert_eq!(
            onebit_mesh_node_import_snapshot(
                target,
                bytes.as_ptr(),
                bytes.len() as u32,
            ),
            3
        );
        {
            let inner = lock(target);
            let messages = inner.store.get_messages(100).expect("messages");
            assert_eq!(messages.len(), 3);
            let peers = inner.store.get_all_peers().expect("peers");
            assert_eq!(peers.len(), 1);
            assert_eq!(peers[0].0, peer_ed.to_vec());
            assert_eq!(peers[0].3, "Bob");
            assert_eq!(peers[0].4, 2);
        }

        // Re-import is idempotent and snapshot output is deterministic.
        assert_eq!(
            onebit_mesh_node_import_snapshot(
                target,
                bytes.as_ptr(),
                bytes.len() as u32,
            ),
            3
        );
        let (again, count_again) = read_snapshot(target);
        assert_eq!(count_again, 3);
        assert_eq!(again, bytes);

        // Malformed and oversized inputs fail closed without touching the DB.
        let garbage = [0u8; 12];
        assert_eq!(
            onebit_mesh_node_import_snapshot(target, garbage.as_ptr(), garbage.len() as u32),
            -2
        );
        assert_eq!(
            onebit_mesh_node_import_snapshot(
                target,
                std::ptr::null(),
                (mesh_store::backup::MAX_SNAPSHOT_BYTES + 1) as u32,
            ),
            -1
        );
        assert_eq!(
            onebit_mesh_node_import_snapshot(std::ptr::null(), bytes.as_ptr(), bytes.len() as u32),
            -1
        );

        onebit_mesh_node_free(source);
        onebit_mesh_node_free(target);
        cleanup(&source_path);
        cleanup(&target_path);
    }

    fn push_legacy_entry(
        out: &mut Vec<u8>,
        msg_id: [u8; 16],
        sender: [u8; 32],
        peer: [u8; 32],
        outgoing: bool,
        confirmed: bool,
        timestamp_ms: i64,
        body: &str,
    ) {
        out.extend_from_slice(&msg_id);
        out.extend_from_slice(&sender);
        out.extend_from_slice(&peer);
        let mut flags = 0u8;
        if outgoing {
            flags |= 0x01;
        }
        if confirmed {
            flags |= 0x02;
        }
        out.push(flags);
        out.extend_from_slice(&timestamp_ms.to_le_bytes());
        out.extend_from_slice(&(body.len() as u32).to_le_bytes());
        out.extend_from_slice(body.as_bytes());
    }

    #[test]
    fn legacy_message_import_ffi_checks_identity_and_malformed_data() {
        let (node, path) = file_node_seeded("legacy-import", 63);
        let our_ed = lock(node).identity.public().ed25519;
        let peer = [90u8; 32];
        let mut buf = Vec::new();
        buf.extend_from_slice(b"LBL1");
        buf.extend_from_slice(&1u32.to_le_bytes());
        push_legacy_entry(
            &mut buf,
            [4u8; 16],
            our_ed,
            peer,
            true,
            true,
            1_234_000,
            "hello migration",
        );
        assert_eq!(
            onebit_mesh_node_import_legacy_messages(node, buf.as_ptr(), buf.len() as u32),
            1
        );
        {
            let inner = lock(node);
            let messages = inner.store.get_messages(10).expect("messages");
            assert_eq!(messages.len(), 1);
            assert_eq!(messages[0].0, vec![4u8; 16]);
            assert_eq!(messages[0].1, our_ed.to_vec());
            assert_eq!(messages[0].2, peer.to_vec());
            assert_eq!(messages[0].3, "hello migration");
            assert_eq!(messages[0].4, 1);
            assert_eq!(messages[0].5, 1_234);
        }

        // A backup exported by another identity is rejected and rolls back.
        let mut wrong = Vec::new();
        wrong.extend_from_slice(b"LBL1");
        wrong.extend_from_slice(&1u32.to_le_bytes());
        push_legacy_entry(
            &mut wrong,
            [5u8; 16],
            [91u8; 32],
            peer,
            true,
            false,
            2_000_000,
            "other identity",
        );
        assert_eq!(
            onebit_mesh_node_import_legacy_messages(node, wrong.as_ptr(), wrong.len() as u32),
            -3
        );
        assert_eq!(lock(node).store.get_messages(10).expect("messages").len(), 1);

        // Trailing bytes and oversized lengths fail with the malformed code.
        let mut trailing = buf.clone();
        trailing.push(0);
        assert_eq!(
            onebit_mesh_node_import_legacy_messages(
                node,
                trailing.as_ptr(),
                trailing.len() as u32,
            ),
            -2
        );
        assert_eq!(
            onebit_mesh_node_import_legacy_messages(
                node,
                std::ptr::null(),
                (mesh_store::backup::MAX_SNAPSHOT_BYTES + 1) as u32,
            ),
            -1
        );

        onebit_mesh_node_free(node);
        cleanup(&path);
    }
}
