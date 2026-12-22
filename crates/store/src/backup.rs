//! Bounded, versioned snapshot format for encrypted Lattice data backups.
//!
//! A snapshot contains the durable user data held in the SQLCipher database:
//! direct-message conversations and messages (including attachment paths and
//! delivery status), peers with trust/encounter state, this device's network
//! enrollment, and nodes this device provisioned. Identity private seeds and
//! device-local relay/dedupe/accountability state are deliberately excluded:
//! identity is recovered through the separate recovery-code flow, while relay
//! bundles, seen packet IDs and transmission logs are ephemeral to one device.
//!
//! The wire format is little-endian and fully length/count bounded so a
//! malformed or hostile backup fails before any database write begins. All
//! imports run in a single SQLite transaction.

use mesh_crypto::provision::{Enrollment, ProvisionedPeer};
use mesh_protocol::ids::PacketId;
use rusqlite::params;

use crate::model::StoreError;
use crate::sqlite::SqliteStore;

pub const SNAPSHOT_MAGIC: &[u8; 4] = b"LBSN";
pub const SNAPSHOT_VERSION: u32 = 1;
pub const MAX_SNAPSHOT_BYTES: usize = 64 * 1024 * 1024;
pub const MAX_SNAPSHOT_MESSAGES: usize = 200_000;
pub const MAX_SNAPSHOT_CONVERSATIONS: usize = 200_000;
pub const MAX_SNAPSHOT_PEERS: usize = 50_000;
pub const MAX_SNAPSHOT_PROVISIONED: usize = 50_000;
pub const MAX_MESSAGE_BODY_BYTES: usize = 4 * 1024 * 1024;
pub const MAX_ATTACHMENT_PATH_BYTES: usize = 4 * 1024;
pub const MAX_CONVERSATION_TITLE_BYTES: usize = 16 * 1024;
pub const MAX_MLS_STATE_BYTES: usize = 4 * 1024 * 1024;
pub const MAX_NICKNAME_BYTES: usize = 4 * 1024;

pub const LEGACY_MESSAGES_MAGIC: &[u8; 4] = b"LBL1";
pub const MAX_LEGACY_MESSAGES: usize = 200_000;
const MAX_LEGACY_BODY_BYTES: usize = 4 * 1024 * 1024;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SnapshotMessage {
    pub msg_id: [u8; 16],
    pub conv_id: [u8; 16],
    pub sender_id: [u8; 32],
    pub peer_id: [u8; 32],
    pub body: String,
    pub attachment_path: Option<String>,
    pub status: i64,
    pub created_at: i64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SnapshotConversation {
    pub conv_id: [u8; 16],
    pub conv_type: i64,
    pub title: Option<String>,
    pub mls_group_state: Option<Vec<u8>>,
    pub updated_at: i64,
}

#[derive(Clone, Debug, PartialEq)]
pub struct SnapshotPeer {
    pub peer_id: [u8; 32],
    pub dest_hint: [u8; 8],
    pub x25519_pub: [u8; 32],
    pub nickname: String,
    pub trust_level: i64,
    pub last_seen_at: i64,
    pub last_rssi: Option<i32>,
    pub encounter_count: u32,
    pub delivery_predictability: f64,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Snapshot {
    pub messages: Vec<SnapshotMessage>,
    pub conversations: Vec<SnapshotConversation>,
    pub peers: Vec<SnapshotPeer>,
    pub enrollment: Option<Enrollment>,
    pub provisioned_peers: Vec<ProvisionedPeer>,
}

impl Snapshot {
    pub fn empty() -> Self {
        Self {
            messages: Vec::new(),
            conversations: Vec::new(),
            peers: Vec::new(),
            enrollment: None,
            provisioned_peers: Vec::new(),
        }
    }

    /// Validate every field length and count before encoding or importing.
    pub fn validate(&self) -> Result<(), StoreError> {
        if self.messages.len() > MAX_SNAPSHOT_MESSAGES {
            return Err(invalid("too many messages"));
        }
        for message in &self.messages {
            if message.msg_id.iter().all(|b| *b == 0) {
                return Err(invalid("message id must not be all zero"));
            }
            if message.conv_id.iter().all(|b| *b == 0) {
                return Err(invalid("conversation id must not be all zero"));
            }
            if message.body.len() > MAX_MESSAGE_BODY_BYTES {
                return Err(invalid("message body is too large"));
            }
            if let Some(path) = &message.attachment_path {
                if path.len() > MAX_ATTACHMENT_PATH_BYTES {
                    return Err(invalid("attachment path is too large"));
                }
            }
        }
        if self.conversations.len() > MAX_SNAPSHOT_CONVERSATIONS {
            return Err(invalid("too many conversations"));
        }
        for conv in &self.conversations {
            if conv.conv_id.iter().all(|b| *b == 0) {
                return Err(invalid("conversation id must not be all zero"));
            }
            if let Some(title) = &conv.title {
                if title.len() > MAX_CONVERSATION_TITLE_BYTES {
                    return Err(invalid("conversation title is too large"));
                }
            }
            if let Some(mls) = &conv.mls_group_state {
                if mls.len() > MAX_MLS_STATE_BYTES {
                    return Err(invalid("conversation MLS state is too large"));
                }
            }
        }
        if self.peers.len() > MAX_SNAPSHOT_PEERS {
            return Err(invalid("too many peers"));
        }
        for peer in &self.peers {
            if peer.peer_id.iter().all(|b| *b == 0) {
                return Err(invalid("peer id must not be all zero"));
            }
            if peer.nickname.len() > MAX_NICKNAME_BYTES {
                return Err(invalid("peer nickname is too large"));
            }
            if !peer.delivery_predictability.is_finite()
                || !(0.0..=1.0).contains(&peer.delivery_predictability)
            {
                return Err(invalid("peer delivery predictability is out of range"));
            }
        }
        if self.provisioned_peers.len() > MAX_SNAPSHOT_PROVISIONED {
            return Err(invalid("too many provisioned peers"));
        }
        for peer in &self.provisioned_peers {
            if peer.peer_id.iter().all(|b| *b == 0) {
                return Err(invalid("provisioned peer id must not be all zero"));
            }
        }
        Ok(())
    }

    /// Calculate the exact encoded size of this snapshot using checked arithmetic.
    /// Returns an error if the size would exceed MAX_SNAPSHOT_BYTES or if arithmetic overflows.
    pub fn calculate_encoded_size(&self) -> Result<usize, StoreError> {
        self.validate()?;
        let mut size = 0usize;
        // Magic + version
        size = size.checked_add(4).ok_or_else(|| invalid("size overflow"))?; // MAGIC
        size = size.checked_add(4).ok_or_else(|| invalid("size overflow"))?; // version

        // Messages count + each message
        size = size.checked_add(4).ok_or_else(|| invalid("size overflow"))?; // messages count
        for message in &self.messages {
            size = size.checked_add(16 + 16 + 32 + 32).ok_or_else(|| invalid("size overflow"))?; // fixed fields
            size = size.checked_add(8 + 8).ok_or_else(|| invalid("size overflow"))?; // status + created_at
            // body string: u32 len + bytes
            size = size.checked_add(4).ok_or_else(|| invalid("size overflow"))?;
            size = size.checked_add(message.body.len()).ok_or_else(|| invalid("size overflow"))?;
            // attachment_path: optional string
            if let Some(path) = &message.attachment_path {
                size = size.checked_add(1 + 4 + path.len()).ok_or_else(|| invalid("size overflow"))?;
            } else {
                size = size.checked_add(1).ok_or_else(|| invalid("size overflow"))?;
            }
        }

        // Conversations count + each conversation
        size = size.checked_add(4).ok_or_else(|| invalid("size overflow"))?; // conversations count
        for conv in &self.conversations {
            size = size.checked_add(16).ok_or_else(|| invalid("size overflow"))?; // conv_id
            size = size.checked_add(8 + 8).ok_or_else(|| invalid("size overflow"))?; // conv_type + updated_at
            // title: optional string
            if let Some(title) = &conv.title {
                size = size.checked_add(1 + 4 + title.len()).ok_or_else(|| invalid("size overflow"))?;
            } else {
                size = size.checked_add(1).ok_or_else(|| invalid("size overflow"))?;
            }
            // mls_group_state: optional bytes
            if let Some(mls) = &conv.mls_group_state {
                size = size.checked_add(1 + 4 + mls.len()).ok_or_else(|| invalid("size overflow"))?;
            } else {
                size = size.checked_add(1).ok_or_else(|| invalid("size overflow"))?;
            }
        }

        // Peers count + each peer
        size = size.checked_add(4).ok_or_else(|| invalid("size overflow"))?; // peers count
        for peer in &self.peers {
            size = size.checked_add(32 + 8 + 32).ok_or_else(|| invalid("size overflow"))?; // peer_id + dest_hint + x25519_pub
            // nickname string
            size = size.checked_add(4 + peer.nickname.len()).ok_or_else(|| invalid("size overflow"))?;
            size = size.checked_add(8 + 8).ok_or_else(|| invalid("size overflow"))?; // trust_level + last_seen_at
            // last_rssi: optional i32 - 1 byte flag, plus 4 bytes if Some
            size = size.checked_add(1).ok_or_else(|| invalid("size overflow"))?; // flag byte
            if peer.last_rssi.is_some() {
                size = size.checked_add(4).ok_or_else(|| invalid("size overflow"))?; // i32 value
            }
            size = size.checked_add(4 + 8).ok_or_else(|| invalid("size overflow"))?; // encounter_count + delivery_predictability
        }

        // Enrollment
        size = size.checked_add(1).ok_or_else(|| invalid("size overflow"))?; // flag
        if let Some(enrollment) = &self.enrollment {
            size = size.checked_add(16 + 4 + 4 + 4 + 32 + 16 + 8 + 8 + 8).ok_or_else(|| invalid("size overflow"))?;
        }

        // Provisioned peers count + each
        size = size.checked_add(4).ok_or_else(|| invalid("size overflow"))?; // count
        for peer in &self.provisioned_peers {
            size = size.checked_add(32 + 16 + 4 + 4 + 4 + 16 + 32 + 8 + 8).ok_or_else(|| invalid("size overflow"))?;
        }

        if size > MAX_SNAPSHOT_BYTES {
            return Err(invalid("snapshot exceeds maximum size"));
        }
        Ok(size)
    }

    /// Encode this snapshot into the bounded binary format.
    /// Pre-calculates the exact size before allocation to prevent excessive memory usage.
    pub fn encode(&self) -> Result<Vec<u8>, StoreError> {
        let size = self.calculate_encoded_size()?;
        let mut out = Vec::with_capacity(size);
        out.extend_from_slice(SNAPSHOT_MAGIC);
        put_u32(&mut out, SNAPSHOT_VERSION);

        put_len(&mut out, self.messages.len(), "messages")?;
        for message in &self.messages {
            out.extend_from_slice(&message.msg_id);
            out.extend_from_slice(&message.conv_id);
            out.extend_from_slice(&message.sender_id);
            out.extend_from_slice(&message.peer_id);
            put_i64(&mut out, message.status);
            put_i64(&mut out, message.created_at);
            put_str(&mut out, &message.body)?;
            put_opt_str(&mut out, message.attachment_path.as_deref())?;
        }

        put_len(&mut out, self.conversations.len(), "conversations")?;
        for conv in &self.conversations {
            out.extend_from_slice(&conv.conv_id);
            put_i64(&mut out, conv.conv_type);
            put_i64(&mut out, conv.updated_at);
            put_opt_str(&mut out, conv.title.as_deref())?;
            put_opt_bytes(&mut out, conv.mls_group_state.as_deref())?;
        }

        put_len(&mut out, self.peers.len(), "peers")?;
        for peer in &self.peers {
            out.extend_from_slice(&peer.peer_id);
            out.extend_from_slice(&peer.dest_hint);
            out.extend_from_slice(&peer.x25519_pub);
            put_str(&mut out, &peer.nickname)?;
            put_i64(&mut out, peer.trust_level);
            put_i64(&mut out, peer.last_seen_at);
            match peer.last_rssi {
                Some(rssi) => {
                    out.push(1);
                    out.extend_from_slice(&rssi.to_le_bytes());
                }
                None => out.push(0),
            }
            out.extend_from_slice(&peer.encounter_count.to_le_bytes());
            out.extend_from_slice(&peer.delivery_predictability.to_bits().to_le_bytes());
        }

        match &self.enrollment {
            Some(enrollment) => {
                out.push(1);
                out.extend_from_slice(&enrollment.network_id);
                out.extend_from_slice(&enrollment.role_flags.to_le_bytes());
                out.extend_from_slice(&enrollment.ttl_secs.to_le_bytes());
                out.extend_from_slice(&enrollment.storage_bytes.to_le_bytes());
                out.extend_from_slice(&enrollment.granted_by);
                out.extend_from_slice(&enrollment.grant_id);
                out.extend_from_slice(&enrollment.issued_at.to_le_bytes());
                out.extend_from_slice(&enrollment.expires_at.to_le_bytes());
                out.extend_from_slice(&enrollment.enrolled_at.to_le_bytes());
            }
            None => out.push(0),
        }

        put_len(&mut out, self.provisioned_peers.len(), "provisioned peers")?;
        for peer in &self.provisioned_peers {
            out.extend_from_slice(&peer.peer_id);
            out.extend_from_slice(&peer.network_id);
            out.extend_from_slice(&peer.role_flags.to_le_bytes());
            out.extend_from_slice(&peer.ttl_secs.to_le_bytes());
            out.extend_from_slice(&peer.storage_bytes.to_le_bytes());
            out.extend_from_slice(&peer.grant_id);
            out.extend_from_slice(&peer.granted_by);
            out.extend_from_slice(&peer.issued_at.to_le_bytes());
            out.extend_from_slice(&peer.expires_at.to_le_bytes());
        }

        debug_assert_eq!(out.len(), size, "encoded size must match calculated size");
        if out.len() > MAX_SNAPSHOT_BYTES {
            return Err(invalid("snapshot exceeds maximum size"));
        }
        Ok(out)
    }

    /// Decode a snapshot, rejecting malformed, truncated, oversized or
    /// trailing-garbage input.
    pub fn decode(bytes: &[u8]) -> Result<Self, StoreError> {
        if bytes.len() > MAX_SNAPSHOT_BYTES {
            return Err(invalid("snapshot exceeds maximum size"));
        }
        let mut reader = Reader::new(bytes);
        if reader.fixed::<4>()? != *SNAPSHOT_MAGIC {
            return Err(invalid("bad snapshot magic"));
        }
        let version = reader.u32()?;
        if version != SNAPSHOT_VERSION {
            return Err(invalid("unsupported snapshot version"));
        }

        let message_count = reader.count(MAX_SNAPSHOT_MESSAGES)?;
        let mut messages = Vec::new();
        for _ in 0..message_count {
            let msg_id = reader.fixed::<16>()?;
            let conv_id = reader.fixed::<16>()?;
            let sender_id = reader.fixed::<32>()?;
            let peer_id = reader.fixed::<32>()?;
            let status = reader.i64()?;
            let created_at = reader.i64()?;
            let body = reader.string(MAX_MESSAGE_BODY_BYTES)?;
            let attachment_path = reader.opt_string(MAX_ATTACHMENT_PATH_BYTES)?;
            messages.push(SnapshotMessage {
                msg_id,
                conv_id,
                sender_id,
                peer_id,
                body,
                attachment_path,
                status,
                created_at,
            });
        }

        let conversation_count = reader.count(MAX_SNAPSHOT_CONVERSATIONS)?;
        let mut conversations = Vec::new();
        for _ in 0..conversation_count {
            let conv_id = reader.fixed::<16>()?;
            let conv_type = reader.i64()?;
            let updated_at = reader.i64()?;
            let title = reader.opt_string(MAX_CONVERSATION_TITLE_BYTES)?;
            let mls_group_state = reader.opt_bytes(MAX_MLS_STATE_BYTES)?;
            conversations.push(SnapshotConversation {
                conv_id,
                conv_type,
                title,
                mls_group_state,
                updated_at,
            });
        }

        let peer_count = reader.count(MAX_SNAPSHOT_PEERS)?;
        let mut peers = Vec::new();
        for _ in 0..peer_count {
            let peer_id = reader.fixed::<32>()?;
            let dest_hint = reader.fixed::<8>()?;
            let x25519_pub = reader.fixed::<32>()?;
            let nickname = reader.string(MAX_NICKNAME_BYTES)?;
            let trust_level = reader.i64()?;
            let last_seen_at = reader.i64()?;
            let has_rssi = reader.u8()?;
            let last_rssi = match has_rssi {
                0 => None,
                1 => Some(reader.i32()?),
                _ => return Err(invalid("bad RSSI flag")),
            };
            let encounter_count = reader.u32()?;
            let delivery_predictability = reader.f64()?;
            peers.push(SnapshotPeer {
                peer_id,
                dest_hint,
                x25519_pub,
                nickname,
                trust_level,
                last_seen_at,
                last_rssi,
                encounter_count,
                delivery_predictability,
            });
        }

        let has_enrollment = reader.u8()?;
        let enrollment = match has_enrollment {
            0 => None,
            1 => Some(Enrollment {
                network_id: reader.fixed::<16>()?,
                role_flags: reader.u32()?,
                ttl_secs: reader.u32()?,
                storage_bytes: reader.u32()?,
                granted_by: reader.fixed::<32>()?,
                grant_id: reader.fixed::<16>()?,
                issued_at: reader.u64()?,
                expires_at: reader.u64()?,
                enrolled_at: reader.u64()?,
            }),
            _ => return Err(invalid("bad enrollment flag")),
        };

        let provisioned_count = reader.count(MAX_SNAPSHOT_PROVISIONED)?;
        let mut provisioned_peers = Vec::new();
        for _ in 0..provisioned_count {
            provisioned_peers.push(ProvisionedPeer {
                peer_id: reader.fixed::<32>()?,
                network_id: reader.fixed::<16>()?,
                role_flags: reader.u32()?,
                ttl_secs: reader.u32()?,
                storage_bytes: reader.u32()?,
                grant_id: reader.fixed::<16>()?,
                granted_by: reader.fixed::<32>()?,
                issued_at: reader.u64()?,
                expires_at: reader.u64()?,
            });
        }

        if !reader.finished() {
            return Err(invalid("trailing data in snapshot"));
        }

        let snapshot = Snapshot {
            messages,
            conversations,
            peers,
            enrollment,
            provisioned_peers,
        };
        snapshot.validate()?;
        Ok(snapshot)
    }
}

/// Decode and import a message list from the legacy v2.4.0 plaintext backup
/// format. Returns the number of messages processed.
pub fn legacy_message_count(bytes: &[u8]) -> Result<usize, StoreError> {
    if bytes.len() > MAX_SNAPSHOT_BYTES {
        return Err(invalid("legacy message import exceeds maximum size"));
    }
    let mut reader = Reader::new(bytes);
    if reader.fixed::<4>()? != *LEGACY_MESSAGES_MAGIC {
        return Err(invalid("bad legacy message magic"));
    }
    let count = reader.count(MAX_LEGACY_MESSAGES)?;
    // Dry-run parse so malformed entries fail before any transaction starts.
    for _ in 0..count {
        let _msg_id = reader.fixed::<16>()?;
        let _sender = reader.fixed::<32>()?;
        let _peer = reader.fixed::<32>()?;
        let flags = reader.u8()?;
        if flags & !0x03 != 0 {
            return Err(invalid("bad legacy message flags"));
        }
        let ts = reader.i64()?;
        if ts < 0 {
            return Err(invalid("negative legacy timestamp"));
        }
        let _body = reader.string(MAX_LEGACY_BODY_BYTES)?;
    }
    if !reader.finished() {
        return Err(invalid("trailing data in legacy message import"));
    }
    Ok(count)
}

impl SqliteStore {
    /// Export the durable backup snapshot from this database.
    ///
    /// Enforces aggregate size limits while reading database rows to avoid
    /// collecting unbounded data before checking limits. Returns an error if
    /// the snapshot would exceed `MAX_SNAPSHOT_BYTES` when encoded.
    pub fn export_snapshot(&self) -> Result<Snapshot, StoreError> {
        let mut messages = Vec::new();
        let mut encoded_size_estimate = Self::snapshot_header_overhead_bytes();
        {
            let mut stmt = self.conn.prepare(
                "SELECT msg_id, conv_id, sender_id, peer_id, COALESCE(body_text, ''),
                        attachment_path, status, created_at
                     FROM messages ORDER BY created_at ASC, rowid ASC",
            )?;
            let rows = stmt.query_map([], |row| {
                let body: String = row.get::<_, String>(4)?;
                let attachment_path: Option<String> = row.get::<_, Option<String>>(5)?;
                let msg_id: Vec<u8> = row.get::<_, Vec<u8>>(0)?;
                let conv_id: Vec<u8> = row.get::<_, Vec<u8>>(1)?;
                let sender_id: Vec<u8> = row.get::<_, Vec<u8>>(2)?;
                let peer_id: Vec<u8> = row.get::<_, Vec<u8>>(3)?;
                let status: i64 = row.get(6)?;
                let created_at: i64 = row.get(7)?;
                Ok((msg_id, conv_id, sender_id, peer_id, body, attachment_path, status, created_at))
            })?;
            for row in rows {
                let (msg_id, conv_id, sender_id, peer_id, body, attachment_path, status, created_at) = row?;
                if messages.len() >= MAX_SNAPSHOT_MESSAGES {
                    return Err(invalid("too many messages"));
                }
                let body_len = body.len();
                if body_len > MAX_MESSAGE_BODY_BYTES {
                    return Err(invalid("message body is too large"));
                }
                if let Some(ref path) = attachment_path {
                    if path.len() > MAX_ATTACHMENT_PATH_BYTES {
                        return Err(invalid("attachment path is too large"));
                    }
                }
                // Estimate encoded size for this message:
                // 16+16+32+32 + 8+8 + u32_len(body) + body_len + 1+u32_len(path)+path_len
                let msg_overhead = 16 + 16 + 32 + 32 + 8 + 8;
                let body_field = 4 + body_len;
                let path_field = if attachment_path.is_some() { 1 + 4 + attachment_path.as_ref().unwrap().len() } else { 1 };
                encoded_size_estimate = encoded_size_estimate
                    .checked_add(msg_overhead)
                    .and_then(|v| v.checked_add(body_field))
                    .and_then(|v| v.checked_add(path_field))
                    .ok_or_else(|| invalid("snapshot size estimate overflow"))?;
                if encoded_size_estimate > MAX_SNAPSHOT_BYTES {
                    return Err(invalid("snapshot exceeds maximum size"));
                }
                messages.push(SnapshotMessage {
                    msg_id: fixed_i(msg_id, "msg_id")?,
                    conv_id: fixed_i(conv_id, "conv_id")?,
                    sender_id: fixed_i(sender_id, "sender_id")?,
                    peer_id: fixed_i(peer_id, "peer_id")?,
                    body,
                    attachment_path,
                    status,
                    created_at,
                });
            }
        }

        let mut conversations = Vec::new();
        {
            let mut stmt = self.conn.prepare(
                "SELECT conv_id, conv_type, updated_at, title, mls_group_state
                 FROM conversations ORDER BY updated_at ASC, conv_id ASC",
            )?;
            let rows = stmt.query_map([], |row| {
                let title: Option<String> = row.get::<_, Option<String>>(3)?;
                let mls_group_state: Option<Vec<u8>> = row.get::<_, Option<Vec<u8>>>(4)?;
                let conv_id: Vec<u8> = row.get::<_, Vec<u8>>(0)?;
                let conv_type: i64 = row.get(1)?;
                let updated_at: i64 = row.get(2)?;
                Ok((conv_id, conv_type, updated_at, title, mls_group_state))
            })?;
            for row in rows {
                let (conv_id, conv_type, updated_at, title, mls_group_state) = row?;
                if conversations.len() >= MAX_SNAPSHOT_CONVERSATIONS {
                    return Err(invalid("too many conversations"));
                }
                if let Some(ref t) = title {
                    if t.len() > MAX_CONVERSATION_TITLE_BYTES {
                        return Err(invalid("conversation title is too large"));
                    }
                }
                if let Some(ref mls) = mls_group_state {
                    if mls.len() > MAX_MLS_STATE_BYTES {
                        return Err(invalid("conversation MLS state is too large"));
                    }
                }
                // Estimate: 16 + 8 + 8 + 1+u32_len(title)+title_len + 1+u32_len(mls)+mls_len
                let title_field = title.as_ref().map(|t| 1 + 4 + t.len()).unwrap_or(1);
                let mls_field = mls_group_state.as_ref().map(|m| 1 + 4 + m.len()).unwrap_or(1);
                encoded_size_estimate = encoded_size_estimate
                    .checked_add(16 + 8 + 8)
                    .and_then(|v| v.checked_add(title_field))
                    .and_then(|v| v.checked_add(mls_field))
                    .ok_or_else(|| invalid("snapshot size estimate overflow"))?;
                if encoded_size_estimate > MAX_SNAPSHOT_BYTES {
                    return Err(invalid("snapshot exceeds maximum size"));
                }
                conversations.push(SnapshotConversation {
                    conv_id: fixed_i(conv_id, "conv_id")?,
                    conv_type,
                    updated_at,
                    title,
                    mls_group_state,
                });
            }
        }

        let mut peers = Vec::new();
        {
            let mut stmt = self.conn.prepare(
                "SELECT peer_id, dest_hint, x25519_pub, nickname, trust_level,
                        last_seen_at, last_rssi, encounter_count, delivery_predictability
                 FROM peers ORDER BY peer_id ASC",
            )?;
            let rows = stmt.query_map([], |row| {
                let nickname: String = row.get::<_, String>(3)?;
                let peer_id: Vec<u8> = row.get::<_, Vec<u8>>(0)?;
                let dest_hint: Vec<u8> = row.get::<_, Vec<u8>>(1)?;
                let x25519_pub: Vec<u8> = row.get::<_, Vec<u8>>(2)?;
                let trust_level: i64 = row.get(4)?;
                let last_seen_at: i64 = row.get(5)?;
                let last_rssi: Option<i64> = row.get(6)?;
                let encounter_count: i64 = row.get(7)?;
                let delivery_predictability: f64 = row.get(8)?;
                Ok((peer_id, dest_hint, x25519_pub, nickname, trust_level, last_seen_at, last_rssi, encounter_count, delivery_predictability))
            })?;
            for row in rows {
                let (peer_id, dest_hint, x25519_pub, nickname, trust_level, last_seen_at, last_rssi, encounter_count, delivery_predictability) = row?;
                if peers.len() >= MAX_SNAPSHOT_PEERS {
                    return Err(invalid("too many peers"));
                }
                if nickname.len() > MAX_NICKNAME_BYTES {
                    return Err(invalid("peer nickname is too large"));
                }
                if !delivery_predictability.is_finite() || !(0.0..=1.0).contains(&delivery_predictability) {
                    return Err(invalid("peer delivery predictability is out of range"));
                }
                // Estimate: 32 + 8 + 32 + u32_len(nickname) + nickname_len + 8 + 8 + 1+4 + 8
                let nickname_field = 4 + nickname.len();
                encoded_size_estimate = encoded_size_estimate
                    .checked_add(32 + 8 + 32)
                    .and_then(|v| v.checked_add(nickname_field))
                    .and_then(|v| v.checked_add(8 + 8 + 1 + 4 + 8))
                    .ok_or_else(|| invalid("snapshot size estimate overflow"))?;
                if encoded_size_estimate > MAX_SNAPSHOT_BYTES {
                    return Err(invalid("snapshot exceeds maximum size"));
                }
                peers.push(SnapshotPeer {
                    peer_id: fixed_i(peer_id, "peer_id")?,
                    dest_hint: fixed_i(dest_hint, "dest_hint")?,
                    x25519_pub: fixed_i(x25519_pub, "x25519_pub")?,
                    nickname,
                    trust_level,
                    last_seen_at,
                    last_rssi: last_rssi.map(|v| v as i32),
                    encounter_count: encounter_count as u32,
                    delivery_predictability,
                });
            }
        }

        let enrollment = self.get_enrollment()?;
        let provisioned_peers = self.get_provisioned_peers()?;

        // Estimate enrollment and provisioned peers overhead
        if enrollment.is_some() {
            encoded_size_estimate = encoded_size_estimate
                .checked_add(1 + 16 + 4 + 4 + 4 + 32 + 16 + 8 + 8 + 8)
                .ok_or_else(|| invalid("snapshot size estimate overflow"))?;
        }
        for peer in &provisioned_peers {
            if provisioned_peers.len() >= MAX_SNAPSHOT_PROVISIONED {
                return Err(invalid("too many provisioned peers"));
            }
            encoded_size_estimate = encoded_size_estimate
                .checked_add(32 + 16 + 4 + 4 + 4 + 16 + 32 + 8 + 8)
                .ok_or_else(|| invalid("snapshot size estimate overflow"))?;
            if encoded_size_estimate > MAX_SNAPSHOT_BYTES {
                return Err(invalid("snapshot exceeds maximum size"));
            }
        }

        let snapshot = Snapshot {
            messages,
            conversations,
            peers,
            enrollment,
            provisioned_peers,
        };
        snapshot.validate()?;
        Ok(snapshot)
    }

    /// Returns the fixed header overhead (magic + version + count fields) in bytes.
    fn snapshot_header_overhead_bytes() -> usize {
        4 + // magic
        4 + // version
        4 + // messages count
        4 + // conversations count
        4 + // peers count
        1 + // enrollment flag
        4 // provisioned peers count
    }

    /// Encode this database's snapshot bytes.
    pub fn export_snapshot_bytes(&self) -> Result<Vec<u8>, StoreError> {
        self.export_snapshot()?.encode()
    }

    /// Decode and import a snapshot in one transaction. Existing rows with the
    /// same primary keys are updated in place (never duplicated), and trust /
    /// confirmation state never moves backwards. A failure rolls back every
    /// row from this import.
    pub fn import_snapshot_bytes(&mut self, bytes: &[u8]) -> Result<usize, StoreError> {
        let snapshot = Snapshot::decode(bytes)?;
        self.import_snapshot(&snapshot)
    }

    /// Import a decoded snapshot in one transaction. Returns the number of
    /// messages processed.
    pub fn import_snapshot(&mut self, snapshot: &Snapshot) -> Result<usize, StoreError> {
        snapshot.validate()?;
        let processed = snapshot.messages.len();
        let tx = self.conn.transaction()?;

        for conv in &snapshot.conversations {
            tx.execute(
                "INSERT INTO conversations (conv_id, conv_type, title, mls_group_state, updated_at)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(conv_id) DO UPDATE SET
                    conv_type = excluded.conv_type,
                    title = COALESCE(excluded.title, conversations.title),
                    mls_group_state = COALESCE(excluded.mls_group_state, conversations.mls_group_state),
                    updated_at = MAX(conversations.updated_at, excluded.updated_at)",
                params![
                    &conv.conv_id[..],
                    conv.conv_type,
                    conv.title,
                    conv.mls_group_state,
                    conv.updated_at,
                ],
            )?;
        }

        for message in &snapshot.messages {
            tx.execute(
                "INSERT INTO conversations (conv_id, conv_type, updated_at)
                 VALUES (?1, 1, ?2)
                 ON CONFLICT(conv_id) DO UPDATE SET
                    updated_at = MAX(conversations.updated_at, excluded.updated_at)",
                params![&message.conv_id[..], message.created_at],
            )?;
            tx.execute(
                "INSERT INTO messages
                    (msg_id, conv_id, sender_id, peer_id, body_text, attachment_path,
                     status, created_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
                 ON CONFLICT(msg_id) DO UPDATE SET
                    conv_id = excluded.conv_id,
                    sender_id = excluded.sender_id,
                    peer_id = excluded.peer_id,
                    body_text = excluded.body_text,
                    attachment_path = excluded.attachment_path,
                    status = MAX(messages.status, excluded.status),
                    created_at = excluded.created_at",
                params![
                    &message.msg_id[..],
                    &message.conv_id[..],
                    &message.sender_id[..],
                    &message.peer_id[..],
                    message.body,
                    message.attachment_path,
                    message.status,
                    message.created_at,
                ],
            )?;
        }

        for peer in &snapshot.peers {
            tx.execute(
                "INSERT INTO peers
                    (peer_id, dest_hint, x25519_pub, nickname, trust_level, last_seen_at,
                     last_rssi, encounter_count, delivery_predictability)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                 ON CONFLICT(peer_id) DO UPDATE SET
                    dest_hint = excluded.dest_hint,
                    x25519_pub = CASE
                        WHEN excluded.x25519_pub = x'0000000000000000000000000000000000000000000000000000000000000000'
                        THEN peers.x25519_pub ELSE excluded.x25519_pub END,
                    nickname = excluded.nickname,
                    trust_level = MAX(peers.trust_level, excluded.trust_level),
                    last_seen_at = MAX(peers.last_seen_at, excluded.last_seen_at),
                    last_rssi = COALESCE(excluded.last_rssi, peers.last_rssi),
                    encounter_count = MAX(peers.encounter_count, excluded.encounter_count),
                    delivery_predictability = MAX(peers.delivery_predictability, excluded.delivery_predictability)",
                params![
                    &peer.peer_id[..],
                    &peer.dest_hint[..],
                    &peer.x25519_pub[..],
                    peer.nickname,
                    peer.trust_level,
                    peer.last_seen_at,
                    peer.last_rssi.map(|v| v as i64),
                    peer.encounter_count as i64,
                    peer.delivery_predictability,
                ],
            )?;
        }

        if let Some(enrollment) = &snapshot.enrollment {
            tx.execute(
                "INSERT INTO enrollment
                    (id, network_id, role_flags, ttl_secs, storage_bytes, granted_by,
                     grant_id, issued_at, expires_at, enrolled_at)
                 VALUES (1, ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                 ON CONFLICT(id) DO UPDATE SET
                    network_id = excluded.network_id,
                    role_flags = excluded.role_flags,
                    ttl_secs = excluded.ttl_secs,
                    storage_bytes = excluded.storage_bytes,
                    granted_by = excluded.granted_by,
                    grant_id = excluded.grant_id,
                    issued_at = excluded.issued_at,
                    expires_at = excluded.expires_at,
                    enrolled_at = excluded.enrolled_at",
                params![
                    &enrollment.network_id[..],
                    enrollment.role_flags as i64,
                    enrollment.ttl_secs as i64,
                    enrollment.storage_bytes as i64,
                    &enrollment.granted_by[..],
                    &enrollment.grant_id[..],
                    enrollment.issued_at as i64,
                    enrollment.expires_at as i64,
                    enrollment.enrolled_at as i64,
                ],
            )?;
        }

        for peer in &snapshot.provisioned_peers {
            tx.execute(
                "INSERT INTO provisioned_peers
                    (peer_id, network_id, role_flags, ttl_secs, storage_bytes,
                     grant_id, granted_by, issued_at, expires_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                 ON CONFLICT(peer_id) DO UPDATE SET
                    network_id = excluded.network_id,
                    role_flags = excluded.role_flags,
                    ttl_secs = excluded.ttl_secs,
                    storage_bytes = excluded.storage_bytes,
                    grant_id = excluded.grant_id,
                    granted_by = excluded.granted_by,
                    issued_at = excluded.issued_at,
                    expires_at = excluded.expires_at",
                params![
                    &peer.peer_id[..],
                    &peer.network_id[..],
                    peer.role_flags as i64,
                    peer.ttl_secs as i64,
                    peer.storage_bytes as i64,
                    &peer.grant_id[..],
                    &peer.granted_by[..],
                    peer.issued_at as i64,
                    peer.expires_at as i64,
                ],
            )?;
        }

        tx.commit()?;
        Ok(processed)
    }

    /// Import messages from the legacy v2.4.0 plaintext JSON backup (encoded
    /// as bounded binary by Kotlin). This device's identity is `our_ed`; an
    /// outgoing record whose sender is a different non-zero key is rejected so
    /// another identity's backup cannot be silently mixed in. Returns the
    /// number of messages processed.
    pub fn import_legacy_messages(
        &mut self,
        our_ed: &[u8; 32],
        bytes: &[u8],
    ) -> Result<usize, StoreError> {
        let count = legacy_message_count(bytes)?;
        let mut reader = Reader::new(bytes);
        let _magic = reader.fixed::<4>()?;
        let _count = reader.u32()?;
        let tx = self.conn.transaction()?;

        for _ in 0..count {
            let msg_id = reader.fixed::<16>()?;
            let sender = reader.fixed::<32>()?;
            let peer = reader.fixed::<32>()?;
            let flags = reader.u8()?;
            let timestamp_ms = reader.i64()?;
            let body = reader.string(MAX_LEGACY_BODY_BYTES)?;
            let outgoing = flags & 0x01 != 0;
            let confirmed = flags & 0x02 != 0;
            if msg_id.iter().all(|b| *b == 0) {
                return Err(invalid("legacy message id must not be all zero"));
            }
            let (sender_id, peer_id, other, status) = if outgoing {
                if sender.iter().any(|b| *b != 0) && sender != *our_ed {
                    return Err(invalid(
                        "legacy backup belongs to a different identity",
                    ));
                }
                if peer.iter().all(|b| *b == 0) {
                    return Err(invalid("legacy outgoing message has no recipient"));
                }
                (*our_ed, peer, peer, if confirmed { 1 } else { 0 })
            } else {
                if sender.iter().all(|b| *b == 0) {
                    return Err(invalid("legacy incoming message has no sender"));
                }
                (sender, sender, sender, 1)
            };
            let created_at = timestamp_ms / 1_000;
            let conv_id = conversation_id(our_ed, &other);
            tx.execute(
                "INSERT INTO conversations (conv_id, conv_type, updated_at)
                 VALUES (?1, 1, ?2)
                 ON CONFLICT(conv_id) DO UPDATE SET
                    updated_at = MAX(conversations.updated_at, excluded.updated_at)",
                params![&conv_id[..], created_at],
            )?;
            tx.execute(
                "INSERT INTO messages
                    (msg_id, conv_id, sender_id, peer_id, body_text, attachment_path,
                     status, created_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, NULL, ?6, ?7)
                 ON CONFLICT(msg_id) DO UPDATE SET
                    conv_id = excluded.conv_id,
                    sender_id = excluded.sender_id,
                    peer_id = excluded.peer_id,
                    body_text = excluded.body_text,
                    status = MAX(messages.status, excluded.status),
                    created_at = excluded.created_at",
                params![
                    &msg_id[..],
                    &conv_id[..],
                    &sender_id[..],
                    &peer_id[..],
                    body,
                    status,
                    created_at,
                ],
            )?;
        }

        if !reader.finished() {
            return Err(invalid("trailing data in legacy message import"));
        }
        tx.commit()?;
        Ok(count)
    }
}

fn conversation_id(a: &[u8; 32], b: &[u8; 32]) -> [u8; 16] {
    let (lo, hi) = if a <= b { (a, b) } else { (b, a) };
    PacketId::derive(b"mesh/conversation", &[lo, hi]).0
}

fn invalid(message: &str) -> StoreError {
    StoreError::Other(format!("invalid backup snapshot: {message}"))
}

fn fixed_i<const N: usize>(bytes: Vec<u8>, name: &str) -> rusqlite::Result<[u8; N]> {
    bytes.try_into().map_err(|_| {
        rusqlite::Error::FromSqlConversionFailure(
            0,
            rusqlite::types::Type::Blob,
            Box::new(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                format!("{name} must be {N} bytes"),
            )),
        )
    })
}

fn put_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn put_i64(out: &mut Vec<u8>, value: i64) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn put_len(out: &mut Vec<u8>, len: usize, what: &str) -> Result<(), StoreError> {
    if len > u32::MAX as usize {
        return Err(invalid(what));
    }
    put_u32(out, len as u32);
    Ok(())
}

fn put_str(out: &mut Vec<u8>, value: &str) -> Result<(), StoreError> {
    put_len(out, value.len(), "string")?;
    out.extend_from_slice(value.as_bytes());
    Ok(())
}

fn put_opt_str(out: &mut Vec<u8>, value: Option<&str>) -> Result<(), StoreError> {
    match value {
        Some(value) => {
            out.push(1);
            put_str(out, value)?;
        }
        None => out.push(0),
    }
    Ok(())
}

fn put_opt_bytes(out: &mut Vec<u8>, value: Option<&[u8]>) -> Result<(), StoreError> {
    match value {
        Some(value) => {
            out.push(1);
            put_len(out, value.len(), "bytes")?;
            out.extend_from_slice(value);
        }
        None => out.push(0),
    }
    Ok(())
}

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }

    fn finished(&self) -> bool {
        self.pos == self.data.len()
    }

    fn take(&mut self, len: usize) -> Result<&'a [u8], StoreError> {
        let end = self
            .pos
            .checked_add(len)
            .ok_or_else(|| invalid("length overflow"))?;
        if end > self.data.len() {
            return Err(invalid("truncated input"));
        }
        let slice = &self.data[self.pos..end];
        self.pos = end;
        Ok(slice)
    }

    fn fixed<const N: usize>(&mut self) -> Result<[u8; N], StoreError> {
        let bytes = self.take(N)?;
        let mut out = [0u8; N];
        out.copy_from_slice(bytes);
        Ok(out)
    }

    fn u8(&mut self) -> Result<u8, StoreError> {
        Ok(self.take(1)?[0])
    }

    fn u32(&mut self) -> Result<u32, StoreError> {
        Ok(u32::from_le_bytes(self.fixed::<4>()?))
    }

    fn u64(&mut self) -> Result<u64, StoreError> {
        Ok(u64::from_le_bytes(self.fixed::<8>()?))
    }

    fn i32(&mut self) -> Result<i32, StoreError> {
        Ok(i32::from_le_bytes(self.fixed::<4>()?))
    }

    fn i64(&mut self) -> Result<i64, StoreError> {
        Ok(i64::from_le_bytes(self.fixed::<8>()?))
    }

    fn f64(&mut self) -> Result<f64, StoreError> {
        Ok(f64::from_bits(self.u64()?))
    }

    fn count(&mut self, max: usize) -> Result<usize, StoreError> {
        let count = self.u32()? as usize;
        if count > max {
            return Err(invalid("item count exceeds limit"));
        }
        Ok(count)
    }

    fn string(&mut self, max: usize) -> Result<String, StoreError> {
        let len = self.u32()? as usize;
        if len > max {
            return Err(invalid("string exceeds limit"));
        }
        let bytes = self.take(len)?;
        std::str::from_utf8(bytes)
            .map(|s| s.to_string())
            .map_err(|_| invalid("string is not valid UTF-8"))
    }

    fn opt_string(&mut self, max: usize) -> Result<Option<String>, StoreError> {
        match self.u8()? {
            0 => Ok(None),
            1 => Ok(Some(self.string(max)?)),
            _ => Err(invalid("bad optional-string flag")),
        }
    }

    fn opt_bytes(&mut self, max: usize) -> Result<Option<Vec<u8>>, StoreError> {
        match self.u8()? {
            0 => Ok(None),
            1 => {
                let len = self.u32()? as usize;
                if len > max {
                    return Err(invalid("blob exceeds limit"));
                }
                Ok(Some(self.take(len)?.to_vec()))
            }
            _ => Err(invalid("bad optional-bytes flag")),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn message(index: u32, status: i64) -> SnapshotMessage {
        let mut msg_id = [0u8; 16];
        msg_id[..4].copy_from_slice(&index.to_le_bytes());
        msg_id[15] = 1;
        SnapshotMessage {
            msg_id,
            conv_id: [0x11; 16],
            sender_id: [0x22; 32],
            peer_id: [0x33; 32],
            body: format!("message-{index}-{}", "x".repeat((index % 17) as usize)),
            attachment_path: if index % 7 == 0 {
                Some("lattice_media/photo.jpg".into())
            } else {
                None
            },
            status,
            created_at: 1_000 + index as i64,
        }
    }

    fn snapshot_with(count: u32) -> Snapshot {
        Snapshot {
            messages: (0..count).map(|i| message(i, (i % 2) as i64)).collect(),
            conversations: vec![SnapshotConversation {
                conv_id: [0x11; 16],
                conv_type: 1,
                title: Some("Conversation".into()),
                mls_group_state: Some(vec![1, 2, 3]),
                updated_at: 9_999,
            }],
            peers: vec![SnapshotPeer {
                peer_id: [0x33; 32],
                dest_hint: [0x44; 8],
                x25519_pub: [0x55; 32],
                nickname: "Alice".into(),
                trust_level: 2,
                last_seen_at: 12_345,
                last_rssi: Some(-61),
                encounter_count: 7,
                delivery_predictability: 0.75,
            }],
            enrollment: Some(Enrollment {
                network_id: [0x66; 16],
                role_flags: 7,
                ttl_secs: 86_400,
                storage_bytes: 1_048_576,
                granted_by: [0x77; 32],
                grant_id: [0x88; 16],
                issued_at: 100,
                expires_at: 200,
                enrolled_at: 150,
            }),
            provisioned_peers: vec![ProvisionedPeer {
                peer_id: [0x99; 32],
                network_id: [0x66; 16],
                role_flags: 3,
                ttl_secs: 3_600,
                storage_bytes: 524_288,
                grant_id: [0xAA; 16],
                granted_by: [0xBB; 32],
                issued_at: 120,
                expires_at: 180,
            }],
        }
    }

    fn assert_snapshot_equal(actual: &Snapshot, expected: &Snapshot) {
        assert_eq!(actual.messages, expected.messages);
        assert_eq!(actual.conversations, expected.conversations);
        assert_eq!(actual.peers.len(), expected.peers.len());
        for (a, e) in actual.peers.iter().zip(&expected.peers) {
            assert_eq!(a.peer_id, e.peer_id);
            assert_eq!(a.dest_hint, e.dest_hint);
            assert_eq!(a.x25519_pub, e.x25519_pub);
            assert_eq!(a.nickname, e.nickname);
            assert_eq!(a.trust_level, e.trust_level);
            assert_eq!(a.last_seen_at, e.last_seen_at);
            assert_eq!(a.last_rssi, e.last_rssi);
            assert_eq!(a.encounter_count, e.encounter_count);
            assert!((a.delivery_predictability - e.delivery_predictability).abs() < 1e-9);
        }
        assert_eq!(actual.enrollment, expected.enrollment);
        assert_eq!(actual.provisioned_peers, expected.provisioned_peers);
    }

    #[test]
    fn snapshot_codec_and_import_roundtrip_for_sizes_zero_one_500_600() {
        for count in [0u32, 1, 500, 600] {
            let source = snapshot_with(count);
            let bytes = source.encode().expect("encode");
            let decoded = Snapshot::decode(&bytes).expect("decode");
            assert_snapshot_equal(&decoded, &source);

            let mut store = SqliteStore::open_in_memory().expect("store");
            assert_eq!(store.import_snapshot(&decoded).unwrap(), count as usize);
            // Import is idempotent: repeating it must not duplicate rows.
            assert_eq!(store.import_snapshot(&decoded).unwrap(), count as usize);
            let exported = store.export_snapshot().expect("export");
            assert_eq!(exported.messages.len(), count as usize);
            let total_rows: i64 = store
                .conn
                .query_row("SELECT COUNT(*) FROM messages", [], |r| r.get(0))
                .unwrap();
            assert_eq!(total_rows, count as i64);
            if count > 0 {
                assert_eq!(exported.messages[0].body, source.messages[0].body);
                assert_eq!(exported.messages[0].status, source.messages[0].status);
                let last = exported.messages.last().unwrap();
                assert_eq!(last.body, source.messages.last().unwrap().body);
                assert_eq!(
                    last.attachment_path,
                    source.messages.last().unwrap().attachment_path
                );
                assert_eq!(last.created_at, source.messages.last().unwrap().created_at);
                assert_eq!(exported.conversations[0].title.as_deref(), Some("Conversation"));
                assert_eq!(
                    exported.conversations[0].mls_group_state.as_deref(),
                    Some(&[1u8, 2, 3][..])
                );
                assert_eq!(exported.peers[0].last_rssi, Some(-61));
                assert_eq!(exported.peers[0].encounter_count, 7);
                assert_eq!(exported.enrollment, source.enrollment);
                assert_eq!(exported.provisioned_peers, source.provisioned_peers);
            }
        }
    }

    #[test]
    fn snapshot_import_never_downgrades_trust_or_confirmations() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        let mut initial = snapshot_with(1);
        initial.messages[0].status = 1;
        initial.peers[0].trust_level = 2;
        store.import_snapshot(&initial).unwrap();

        let mut older = snapshot_with(1);
        older.messages[0].status = 0;
        older.peers[0].trust_level = 0;
        older.peers[0].nickname = "Renamed".into();
        store.import_snapshot(&older).unwrap();

        let exported = store.export_snapshot().unwrap();
        assert_eq!(exported.messages[0].status, 1);
        assert_eq!(exported.peers[0].trust_level, 2);
        assert_eq!(exported.peers[0].nickname, "Renamed");
        assert_eq!(exported.messages.len(), 1);
    }

    #[test]
    fn malformed_snapshots_are_rejected_and_leave_existing_data_untouched() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        let valid = snapshot_with(2);
        let bytes = valid.encode().unwrap();
        store.import_snapshot_bytes(&bytes).unwrap();
        let before = store.export_snapshot().unwrap();

        // Truncated at many points.
        for cut in [0, 1, 4, 7, 8, 9, 20, bytes.len() - 1] {
            assert!(Snapshot::decode(&bytes[..cut]).is_err(), "cut={cut}");
            assert!(store.import_snapshot_bytes(&bytes[..cut]).is_err());
        }
        // Trailing garbage.
        let mut trailing = bytes.clone();
        trailing.push(0);
        assert!(Snapshot::decode(&trailing).is_err());
        // Bad magic and version.
        let mut bad_magic = bytes.clone();
        bad_magic[0] ^= 0xFF;
        assert!(Snapshot::decode(&bad_magic).is_err());
        let mut bad_version = bytes.clone();
        bad_version[4] = 2;
        assert!(Snapshot::decode(&bad_version).is_err());
        // Huge counts are rejected before allocating.
        let mut huge = Vec::new();
        huge.extend_from_slice(SNAPSHOT_MAGIC);
        huge.extend_from_slice(&1u32.to_le_bytes());
        huge.extend_from_slice(&(MAX_SNAPSHOT_MESSAGES as u32 + 1).to_le_bytes());
        assert!(Snapshot::decode(&huge).is_err());
        // Invalid UTF-8 in a body must fail cleanly.
        let mut bad_utf8 = bytes.clone();
        let needle = b"message-0";
        let pos = bad_utf8
            .windows(needle.len())
            .position(|w| w == needle)
            .unwrap();
        bad_utf8[pos] = 0xFF;
        assert!(Snapshot::decode(&bad_utf8).is_err());
        // Invalid predictability.
        let mut bad_peer = snapshot_with(1);
        bad_peer.peers[0].delivery_predictability = f64::NAN;
        assert!(bad_peer.encode().is_err());

        // The store still holds exactly the previous valid snapshot.
        assert_snapshot_equal(&store.export_snapshot().unwrap(), &before);
    }

    #[test]
    fn snapshot_over_size_limit_is_rejected() {
        // Build a validly shaped header declaring a body larger than the cap
        // without allocating that body.
        let mut bytes = Vec::new();
        bytes.extend_from_slice(SNAPSHOT_MAGIC);
        bytes.extend_from_slice(&SNAPSHOT_VERSION.to_le_bytes());
        bytes.extend_from_slice(&1u32.to_le_bytes());
        bytes.extend_from_slice(&[1u8; 16]);
        bytes.extend_from_slice(&[1u8; 16]);
        bytes.extend_from_slice(&[1u8; 32]);
        bytes.extend_from_slice(&[1u8; 32]);
        bytes.extend_from_slice(&0i64.to_le_bytes());
        bytes.extend_from_slice(&0i64.to_le_bytes());
        bytes.extend_from_slice(&((MAX_MESSAGE_BODY_BYTES as u32) + 1).to_le_bytes());
        assert!(Snapshot::decode(&bytes).is_err());

        // A buffer larger than the hard cap is rejected immediately.
        let oversized = vec![0u8; MAX_SNAPSHOT_BYTES + 1];
        assert!(Snapshot::decode(&oversized).is_err());
    }

    #[test]
    fn snapshot_export_rejects_aggregate_oversize_before_allocation() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        // Create a snapshot that would exceed MAX_SNAPSHOT_BYTES when encoded
        // by inserting many messages with large bodies.
        let large_body = "x".repeat(MAX_MESSAGE_BODY_BYTES);
        let tx = store.conn.transaction().unwrap();
        // First insert the conversation
        tx.execute(
            "INSERT INTO conversations (conv_id, conv_type, updated_at) VALUES (?1, 1, ?2)",
            params![&[0x11u8; 16][..], 1000i64],
        ).unwrap();
        for i in 0..1000 {
            let mut msg_id = [0u8; 16];
            msg_id[..4].copy_from_slice(&(i as u32).to_le_bytes());
            msg_id[15] = 1;
            tx.execute(
                "INSERT INTO messages (msg_id, conv_id, sender_id, peer_id, body_text, attachment_path, status, created_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, NULL, 0, ?6)",
                params![
                    &msg_id[..],
                    &[0x11u8; 16][..],
                    &[0x22u8; 32][..],
                    &[0x33u8; 32][..],
                    &large_body,
                    1000 + i as i64,
                ],
            ).unwrap();
        }
        tx.commit().unwrap();

        // The export should fail with a size limit error, not OOM
        let result = store.export_snapshot();
        assert!(result.is_err());
        let err = result.unwrap_err().to_string();
        assert!(err.contains("snapshot exceeds maximum size") || err.contains("too many messages"));
    }

    fn legacy_record(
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
        out.push(u8::from(outgoing) | (u8::from(confirmed) << 1));
        out.extend_from_slice(&timestamp_ms.to_le_bytes());
        out.extend_from_slice(&(body.len() as u32).to_le_bytes());
        out.extend_from_slice(body.as_bytes());
    }

    fn legacy_buffer(our_ed: &[u8; 32], count: u32) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(LEGACY_MESSAGES_MAGIC);
        out.extend_from_slice(&count.to_le_bytes());
        for i in 0..count {
            let mut id = [0u8; 16];
            id[..4].copy_from_slice(&i.to_le_bytes());
            id[15] = 9;
            let peer = [0x44; 32];
            let outgoing = i % 2 == 0;
            legacy_record(
                &mut out,
                id,
                if outgoing { *our_ed } else { peer },
                peer,
                outgoing,
                i % 3 == 0,
                1_700_000_000_000 + i as i64 * 1_000,
                &format!("legacy-{i}"),
            );
        }
        out
    }

    #[test]
    fn legacy_messages_import_sizes_and_idempotency() {
        let our_ed = [0x22; 32];
        for count in [0u32, 1, 500, 600] {
            let mut store = SqliteStore::open_in_memory().unwrap();
            let buffer = legacy_buffer(&our_ed, count);
            assert_eq!(
                store.import_legacy_messages(&our_ed, &buffer).unwrap(),
                count as usize
            );
            // Repeating the same import is a no-op on row count.
            assert_eq!(
                store.import_legacy_messages(&our_ed, &buffer).unwrap(),
                count as usize
            );
            let messages = store.get_messages(100_000).unwrap();
            assert_eq!(messages.len(), count as usize);
            if count > 0 {
                // Newest last; legacy ms timestamps map to seconds.
                let newest = messages.last().unwrap();
                assert_eq!(newest.5, 1_700_000_000 + count as i64 - 1);
                assert_eq!(newest.3, format!("legacy-{}", count - 1));
                // Even entries are outgoing (our ed), odd incoming (peer).
                let newest_index = count - 1;
                let expected_sender = if newest_index % 2 == 0 { our_ed } else { [0x44u8; 32] };
                assert_eq!(newest.1, expected_sender);
                // Confirm state: incoming always confirmed; outgoing flag kept.
                let first = &messages[0];
                assert_eq!(first.1, our_ed);
                assert_eq!(first.4, 1);
            }
        }
    }

    #[test]
    fn legacy_messages_reject_malformed_and_wrong_identity_without_partial_import() {
        let our_ed = [0x22; 32];
        let other_ed = [0x99; 32];
        let mut store = SqliteStore::open_in_memory().unwrap();

        // Wrong identity: outgoing sender key does not match this device.
        let mut wrong = Vec::new();
        wrong.extend_from_slice(LEGACY_MESSAGES_MAGIC);
        wrong.extend_from_slice(&1u32.to_le_bytes());
        legacy_record(
            &mut wrong,
            [1u8; 16],
            other_ed,
            [0x44; 32],
            true,
            false,
            1_000,
            "alien",
        );
        assert!(store.import_legacy_messages(&our_ed, &wrong).is_err());
        assert!(store.get_messages(10).unwrap().is_empty());

        // Valid first record, invalid second record (zero id): whole import rolls back.
        let mut batch = Vec::new();
        batch.extend_from_slice(LEGACY_MESSAGES_MAGIC);
        batch.extend_from_slice(&2u32.to_le_bytes());
        legacy_record(
            &mut batch,
            [1u8; 16],
            our_ed,
            [0x44; 32],
            true,
            false,
            1_000,
            "ok",
        );
        legacy_record(
            &mut batch,
            [0u8; 16],
            our_ed,
            [0x44; 32],
            false,
            false,
            2_000,
            "bad-id",
        );
        assert!(store.import_legacy_messages(&our_ed, &batch).is_err());
        assert!(store.get_messages(10).unwrap().is_empty());

        // Truncation, bad magic, trailing bytes, bad flags, negative timestamps.
        let valid = legacy_buffer(&our_ed, 2);
        for cut in [0, 1, 4, 7, 8, valid.len() - 1] {
            assert!(store.import_legacy_messages(&our_ed, &valid[..cut]).is_err());
        }
        let mut magic = valid.clone();
        magic[0] = b'X';
        assert!(store.import_legacy_messages(&our_ed, &magic).is_err());
        let mut trailing = valid.clone();
        trailing.push(0);
        assert!(store.import_legacy_messages(&our_ed, &trailing).is_err());
        let mut flags = Vec::new();
        flags.extend_from_slice(LEGACY_MESSAGES_MAGIC);
        flags.extend_from_slice(&1u32.to_le_bytes());
        legacy_record(
            &mut flags,
            [1u8; 16],
            our_ed,
            [0x44; 32],
            true,
            false,
            1_000,
            "bad",
        );
        let flag_pos = 4 + 4 + 16 + 32 + 32;
        flags[flag_pos] = 0x80;
        assert!(store.import_legacy_messages(&our_ed, &flags).is_err());
        assert!(store.get_messages(10).unwrap().is_empty());
    }
}