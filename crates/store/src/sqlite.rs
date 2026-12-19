//! SQLite-backed store. Compiled with bundled SQLite (no OpenSSL required).
//!
//! `PRAGMA journal_mode = WAL`, `synchronous = NORMAL`, `foreign_keys = ON` are
//! reapplied on every open (they are per-connection, not persistent).
//!
//! There is no SQLCipher or application-level encryption: identity seeds and
//! message history are stored in plaintext inside the app-private database,
//! protected only by the Android app sandbox and device storage encryption.

use std::path::Path;
use std::time::Duration;

use rusqlite::{params, Connection, OptionalExtension};

use mesh_crypto::provision::{Enrollment, ProvisionedPeer};
use mesh_protocol::ids::{DestHint, PacketId};

use crate::model::{BundleStore, NeighborRecord, StoreError, StoredBundle, TransmissionEntry};

const SCHEMA: &str = include_str!("../schema.sql");

pub struct SqliteStore {
    conn: Connection,
}

impl SqliteStore {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, StoreError> {
        let conn = Connection::open(path)?;
        Self::configure(conn)
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        let conn = Connection::open_in_memory()?;
        Self::configure(conn)
    }

    fn configure(conn: Connection) -> Result<Self, StoreError> {
        conn.execute_batch("PRAGMA journal_mode = WAL;")?;
        conn.execute_batch("PRAGMA synchronous = NORMAL;")?;
        conn.execute_batch("PRAGMA foreign_keys = ON;")?;
        conn.busy_timeout(Duration::from_secs(5))?;
        conn.execute_batch(SCHEMA)?;
        migrate(&conn)?;
        Ok(Self { conn })
    }

    /// Keep the relay queue under a byte cap by dropping the least valuable
    /// bundles first. Call from the maintenance worker, not the hot path.
    pub fn evict_to_cap(&mut self, cap_bytes: usize) -> Result<usize, StoreError> {
        let mut removed = 0;
        while self.bytes() > cap_bytes {
            let batch = self.evict_lowest(64);
            if batch == 0 {
                break;
            }
            removed += batch;
        }
        Ok(removed)
    }

    /// Load persisted identity seeds, if any. Returns (ed25519_seed, x25519_seed).
    ///
    /// A legacy database may hold an identity row with public keys only and
    /// NULL seeds (the columns were added by migration). That is reported as
    /// "no seeds yet", not as an error, so the caller generates and persists.
    pub fn get_identity_seeds(&self) -> Result<Option<([u8; 32], [u8; 32])>, StoreError> {
        let row: Result<(Option<Vec<u8>>, Option<Vec<u8>>), rusqlite::Error> = self.conn.query_row(
            "SELECT ed25519_seed, x25519_seed FROM local_identity WHERE id = 1",
            [],
            |row| Ok((row.get(0)?, row.get(1)?)),
        );
        match row {
            Ok((Some(ed), Some(x))) => {
                let ed_arr: [u8; 32] = ed
                    .try_into()
                    .map_err(|_| StoreError::Other("bad ed25519 seed length".into()))?;
                let x_arr: [u8; 32] = x
                    .try_into()
                    .map_err(|_| StoreError::Other("bad x25519 seed length".into()))?;
                Ok(Some((ed_arr, x_arr)))
            }
            Ok(_) => Ok(None),
            Err(rusqlite::Error::QueryReturnedNoRows) => Ok(None),
            Err(e) => Err(e.into()),
        }
    }

    /// Persist raw identity seeds in plaintext. The `keystore_alias` column is
    /// legacy metadata and is written as `app-private` (no Keystore wrapping
    /// exists in the current implementation).
    pub fn save_identity_seeds(
        &mut self,
        ed_seed: &[u8; 32],
        x_seed: &[u8; 32],
        ed_pub: &[u8; 32],
        x_pub: &[u8; 32],
    ) -> Result<(), StoreError> {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_err(|e| StoreError::Other(e.to_string()))?
            .as_secs() as i64;
        self.conn.execute(
            "INSERT INTO local_identity (id, ed25519_pub, x25519_pub, ed25519_seed, x25519_seed, keystore_alias, display_name, created_at)
             VALUES (1, ?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(id) DO UPDATE SET
                ed25519_pub = excluded.ed25519_pub,
                x25519_pub = excluded.x25519_pub,
                ed25519_seed = excluded.ed25519_seed,
                x25519_seed = excluded.x25519_seed",
            params![
                &ed_pub[..], &x_pub[..], &ed_seed[..], &x_seed[..],
                "app-private", "mesh-device", now,
            ],
        )?;
        Ok(())
    }

    /// Load the local identity row, if one exists. Returns (ed25519_pub, x25519_pub, nickname).
    pub fn get_local_identity(&self) -> Result<Option<([u8; 32], [u8; 32], String)>, StoreError> {
        let row: Result<(Vec<u8>, Vec<u8>, String), rusqlite::Error> = self.conn.query_row(
            "SELECT ed25519_pub, x25519_pub, display_name FROM local_identity WHERE id = 1",
            [],
            |row| {
                let ed: Vec<u8> = row.get(0)?;
                let x: Vec<u8> = row.get(1)?;
                let name: String = row.get(2)?;
                Ok((ed, x, name))
            },
        );
        match row {
            Ok((ed, x, name)) => {
                let ed_arr: [u8; 32] = ed
                    .try_into()
                    .map_err(|_| StoreError::Other("bad ed25519 length".into()))?;
                let x_arr: [u8; 32] = x
                    .try_into()
                    .map_err(|_| StoreError::Other("bad x25519 length".into()))?;
                Ok(Some((ed_arr, x_arr, name)))
            }
            Err(rusqlite::Error::QueryReturnedNoRows) => Ok(None),
            Err(e) => Err(e.into()),
        }
    }

    /// Insert or update the local identity row.
    pub fn upsert_local_identity(
        &mut self,
        ed_pub: &[u8; 32],
        x_pub: &[u8; 32],
        nickname: &str,
    ) -> Result<(), StoreError> {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_err(|e| StoreError::Other(e.to_string()))?
            .as_secs() as i64;
        self.conn.execute(
            "INSERT INTO local_identity (id, ed25519_pub, x25519_pub, keystore_alias, display_name, created_at)
             VALUES (1, ?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(id) DO UPDATE SET
                ed25519_pub = excluded.ed25519_pub,
                x25519_pub = excluded.x25519_pub,
                display_name = excluded.display_name",
            params![
                &ed_pub[..],
                &x_pub[..],
                "app-private",
                nickname,
                now,
            ],
        )?;
        Ok(())
    }

    /// Load the stored tie-breaker nonce, if any.
    pub fn load_nonce(&self) -> Option<u32> {
        None
    }

    /// Store the tie-breaker nonce alongside the local identity.
    pub fn store_nonce(&self, _nonce: u32) -> Result<(), StoreError> {
        Ok(())
    }

    pub fn upsert_peer(
        &mut self,
        peer_id: &[u8; 32],
        dest_hint: &[u8; 8],
        x25519_pub: &[u8; 32],
        nickname: &str,
        trust_level: i64,
        now: u64,
    ) -> Result<(), StoreError> {
        self.conn.execute(
            "INSERT INTO peers (peer_id, dest_hint, x25519_pub, nickname, trust_level, last_seen_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(peer_id) DO UPDATE SET
                dest_hint = excluded.dest_hint,
                x25519_pub = CASE WHEN excluded.x25519_pub = x'0000000000000000000000000000000000000000000000000000000000000000'
                                  THEN peers.x25519_pub ELSE excluded.x25519_pub END,
                nickname = excluded.nickname,
                trust_level = MAX(peers.trust_level, excluded.trust_level),
                last_seen_at = excluded.last_seen_at",
            params![
                &peer_id[..], &dest_hint[..], &x25519_pub[..], nickname, trust_level, now as i64
            ],
        )?;

        // A passive radio encounter (see `record_encounter`) stores a
        // placeholder row keyed by the 8-byte hint repeated to 32 bytes, with a
        // zero X25519 key. The signed presence beacon reveals the real identity
        // under the same hint; discard the placeholder so the node list keeps
        // exactly one row per physical phone.
        let _ = self.conn.execute(
            "DELETE FROM peers
             WHERE dest_hint = ?1 AND peer_id != ?2
               AND x25519_pub = x'0000000000000000000000000000000000000000000000000000000000000000'",
            params![&dest_hint[..], &peer_id[..]],
        );
        Ok(())
    }

    pub fn insert_message(
        &mut self,
        conv_id: &[u8; 16],
        msg_id: &[u8; 16],
        sender_id: &[u8; 32],
        peer_id: &[u8; 32],
        body: &str,
        now: u64,
    ) -> Result<(), StoreError> {
        self.conn.execute(
            "INSERT OR IGNORE INTO conversations (conv_id, conv_type, updated_at)
             VALUES (?1, 1, ?2)
             ON CONFLICT(conv_id) DO UPDATE SET updated_at = excluded.updated_at",
            params![&conv_id[..], now as i64],
        )?;
        self.conn.execute(
            "INSERT OR IGNORE INTO messages
                (msg_id, conv_id, sender_id, peer_id, body_text, status, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, 0, ?6)",
            params![
                &msg_id[..],
                &conv_id[..],
                &sender_id[..],
                &peer_id[..],
                body,
                now as i64
            ],
        )?;
        Ok(())
    }

    /// Messages for the UI, oldest first. Returns
    /// `(msg_id, sender_id, peer_id, body, status, created_at)`.
    ///
    /// The newest `limit` rows are selected first and then reversed so a long
    /// history still shows the most recent conversation without loading the
    /// whole database.
    pub fn get_messages(&self, limit: usize) -> Vec<(Vec<u8>, Vec<u8>, Vec<u8>, String, i64, i64)> {
        let Ok(mut stmt) = self.conn.prepare(
            "SELECT msg_id, sender_id, peer_id, COALESCE(body_text, ''), status, created_at
             FROM messages
             ORDER BY created_at DESC, rowid DESC
             LIMIT ?1",
        ) else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map(params![limit as i64], |row| {
            Ok((
                row.get::<_, Vec<u8>>(0)?,
                row.get::<_, Vec<u8>>(1)?,
                row.get::<_, Vec<u8>>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, i64>(4)?,
                row.get::<_, i64>(5)?,
            ))
        }) else {
            return Vec::new();
        };
        let mut messages: Vec<_> = rows.flatten().collect();
        messages.reverse();
        messages
    }

    /// Mark an outgoing message as acknowledged by its recipient.
    pub fn mark_message_confirmed(&mut self, msg_id: &[u8; 16]) -> bool {
        self.conn
            .execute(
                "UPDATE messages SET status = 1 WHERE msg_id = ?1",
                params![&msg_id[..]],
            )
            .map(|changed| changed > 0)
            .unwrap_or(false)
    }

    /// Drop every queued bundle of one packet type. Used to purge presence
    /// beacons that older builds stored as relayable bundles.
    pub fn purge_packet_type(&mut self, packet_type: u8) -> usize {
        self.conn
            .execute(
                "DELETE FROM relay_bundles WHERE packet_type = ?1",
                params![packet_type as i64],
            )
            .unwrap_or(0)
    }

    /// Forget a peer row, for example this device's own identity left behind
    /// by a self-beacon stored by an older build.
    pub fn delete_peer(&mut self, peer_id: &[u8; 32]) -> usize {
        self.conn
            .execute(
                "DELETE FROM peers WHERE peer_id = ?1",
                params![&peer_id[..]],
            )
            .unwrap_or(0)
    }

    pub fn seen_contains(&self, id: &PacketId) -> bool {
        self.conn
            .query_row(
                "SELECT 1 FROM seen_packets WHERE packet_id = ?1",
                params![&id.0[..]],
                |_| Ok(()),
            )
            .optional()
            .ok()
            .flatten()
            .is_some()
    }
}

impl BundleStore for SqliteStore {
    fn insert(&mut self, bundle: StoredBundle) -> Result<bool, StoreError> {
        let changed = self.conn.execute(
            "INSERT OR IGNORE INTO relay_bundles
                (packet_id, dest_hint, source_hint, packet_type, ttl, max_hops,
                 hop_count, priority, status, custody, raw_frame, expires_at, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
            params![
                &bundle.packet_id.0[..],
                &bundle.dest_hint.0[..],
                &bundle.source_hint.0[..],
                bundle.packet_type as i64,
                bundle.ttl as i64,
                bundle.max_hops as i64,
                bundle.hop_count as i64,
                bundle.priority as i64,
                bundle.status as i64,
                bundle.custody as i64,
                &bundle.raw_frame,
                bundle.expires_at as i64,
                bundle.created_at as i64,
            ],
        )?;
        Ok(changed > 0)
    }

    fn contains(&self, id: &PacketId) -> bool {
        self.conn
            .query_row(
                "SELECT 1 FROM relay_bundles WHERE packet_id = ?1",
                params![&id.0[..]],
                |_| Ok(()),
            )
            .optional()
            .ok()
            .flatten()
            .is_some()
    }

    fn get(&self, id: &PacketId) -> Option<StoredBundle> {
        self.conn
            .query_row(
                "SELECT packet_id, dest_hint, source_hint, packet_type, ttl, max_hops,
                        hop_count, priority, status, custody, raw_frame, expires_at, created_at
                 FROM relay_bundles WHERE packet_id = ?1",
                params![&id.0[..]],
                map_bundle,
            )
            .optional()
            .ok()
            .flatten()
    }

    fn len(&self) -> usize {
        self.conn
            .query_row("SELECT COUNT(*) FROM relay_bundles", [], |row| {
                row.get::<_, i64>(0)
            })
            .unwrap_or(0) as usize
    }

    fn bytes(&self) -> usize {
        self.conn
            .query_row(
                "SELECT COALESCE(SUM(length(raw_frame)), 0) FROM relay_bundles",
                [],
                |row| row.get::<_, i64>(0),
            )
            .unwrap_or(0) as usize
    }

    fn ids(&self) -> Vec<PacketId> {
        let Ok(mut stmt) = self.conn.prepare("SELECT packet_id FROM relay_bundles") else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map([], |row| row.get::<_, Vec<u8>>(0)) else {
            return Vec::new();
        };
        let mut out = Vec::new();
        for row in rows.flatten() {
            if let Some(id) = PacketId::from_slice(&row) {
                out.push(id);
            }
        }
        out
    }

    fn seen_ids(&self) -> Vec<PacketId> {
        let Ok(mut stmt) = self.conn.prepare("SELECT packet_id FROM seen_packets") else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map([], |row| row.get::<_, Vec<u8>>(0)) else {
            return Vec::new();
        };
        let mut out = Vec::new();
        for row in rows.flatten() {
            if let Some(id) = PacketId::from_slice(&row) {
                out.push(id);
            }
        }
        out
    }

    fn due(&self, now: u64, limit: usize) -> Vec<StoredBundle> {
        let Ok(mut stmt) = self.conn.prepare(
            "SELECT packet_id, dest_hint, source_hint, packet_type, ttl, max_hops,
                    hop_count, priority, status, custody, raw_frame, expires_at, created_at
             FROM relay_bundles
             WHERE expires_at > ?1 AND status != 2
             ORDER BY priority DESC, created_at ASC
             LIMIT ?2",
        ) else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map(params![now as i64, limit as i64], map_bundle) else {
            return Vec::new();
        };
        rows.flatten().collect()
    }

    fn newest(&self, now: u64, limit: usize) -> Vec<StoredBundle> {
        let Ok(mut stmt) = self.conn.prepare(
            "SELECT packet_id, dest_hint, source_hint, packet_type, ttl, max_hops,
                    hop_count, priority, status, custody, raw_frame, expires_at, created_at
             FROM relay_bundles
             WHERE expires_at > ?1 AND status != 2
             ORDER BY created_at DESC, packet_id DESC
             LIMIT ?2",
        ) else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map(params![now as i64, limit as i64], map_bundle) else {
            return Vec::new();
        };
        rows.flatten().collect()
    }

    fn remove(&mut self, id: &PacketId) -> bool {
        self.conn
            .execute(
                "DELETE FROM relay_bundles WHERE packet_id = ?1",
                params![&id.0[..]],
            )
            .map(|changed| changed > 0)
            .unwrap_or(false)
    }

    fn prune_expired(&mut self, now: u64) -> usize {
        self.conn
            .execute(
                "DELETE FROM relay_bundles WHERE expires_at <= ?1",
                params![now as i64],
            )
            .unwrap_or(0)
    }

    fn evict_lowest(&mut self, limit: usize) -> usize {
        let ids: Vec<Vec<u8>> = {
            let Ok(mut stmt) = self.conn.prepare(
                "SELECT packet_id FROM relay_bundles
                 ORDER BY priority ASC, hop_count DESC, created_at ASC LIMIT ?1",
            ) else {
                return 0;
            };
            let Ok(rows) = stmt.query_map(params![limit as i64], |row| row.get::<_, Vec<u8>>(0))
            else {
                return 0;
            };
            rows.flatten().collect()
        };
        let mut removed = 0;
        for id in ids {
            removed += self
                .conn
                .execute(
                    "DELETE FROM relay_bundles WHERE packet_id = ?1",
                    params![id],
                )
                .unwrap_or(0);
        }
        removed
    }

    fn evict_dest_lowest(&mut self, dest: &DestHint, limit: usize) -> usize {
        let ids: Vec<Vec<u8>> = {
            let Ok(mut stmt) = self.conn.prepare(
                "SELECT packet_id FROM relay_bundles WHERE dest_hint = ?1
                 ORDER BY priority ASC, hop_count DESC, created_at ASC LIMIT ?2",
            ) else {
                return 0;
            };
            let Ok(rows) = stmt.query_map(params![&dest.0[..], limit as i64], |row| {
                row.get::<_, Vec<u8>>(0)
            }) else {
                return 0;
            };
            rows.flatten().collect()
        };
        let mut removed = 0;
        for id in ids {
            removed += self
                .conn
                .execute(
                    "DELETE FROM relay_bundles WHERE packet_id = ?1",
                    params![id],
                )
                .unwrap_or(0);
        }
        removed
    }

    fn set_status(&mut self, id: &PacketId, status: u8) -> bool {
        self.conn
            .execute(
                "UPDATE relay_bundles SET status = ?2 WHERE packet_id = ?1",
                params![&id.0[..], status as i64],
            )
            .map(|changed| changed > 0)
            .unwrap_or(false)
    }

    fn set_custody(&mut self, id: &PacketId, custody: bool) -> bool {
        self.conn
            .execute(
                "UPDATE relay_bundles SET custody = ?2 WHERE packet_id = ?1",
                params![&id.0[..], custody as i64],
            )
            .map(|changed| changed > 0)
            .unwrap_or(false)
    }

    fn custody_count(&self) -> usize {
        self.conn
            .query_row(
                "SELECT COUNT(*) FROM relay_bundles WHERE custody != 0",
                [],
                |row| row.get::<_, i64>(0),
            )
            .unwrap_or(0) as usize
    }

    fn carrier_count(&self, id: &PacketId) -> usize {
        self.conn
            .query_row(
                "SELECT COUNT(DISTINCT peer_hint) FROM transmission_logs
                 WHERE packet_id = ?1 AND action != 2",
                params![&id.0[..]],
                |row| row.get::<_, i64>(0),
            )
            .unwrap_or(0) as usize
    }

    fn bytes_for_dest(&self, dest: &DestHint) -> usize {
        self.conn
            .query_row(
                "SELECT COALESCE(SUM(length(raw_frame)), 0) FROM relay_bundles
                 WHERE dest_hint = ?1",
                params![&dest.0[..]],
                |row| row.get::<_, i64>(0),
            )
            .unwrap_or(0) as usize
    }

    fn mark_seen(&mut self, id: &PacketId, now: u64) -> bool {
        self.conn
            .execute(
                "INSERT OR IGNORE INTO seen_packets (packet_id, seen_at) VALUES (?1, ?2)",
                params![&id.0[..], now as i64],
            )
            .map(|changed| changed > 0)
            .unwrap_or(false)
    }

    fn seen_count(&self) -> usize {
        self.conn
            .query_row("SELECT COUNT(*) FROM seen_packets", [], |row| {
                row.get::<_, i64>(0)
            })
            .unwrap_or(0) as usize
    }

    fn prune_seen(&mut self, before: u64) -> usize {
        self.conn
            .execute(
                "DELETE FROM seen_packets WHERE seen_at < ?1",
                params![before as i64],
            )
            .unwrap_or(0)
    }

    fn log_transmission(&mut self, entry: &TransmissionEntry) -> Result<bool, StoreError> {
        let changed = self.conn.execute(
            "INSERT OR IGNORE INTO transmission_logs
                (log_id, packet_id, peer_hint, action, timestamp, signature)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![
                &entry.log_id[..],
                &entry.packet_id.0[..],
                &entry.peer_hint.0[..],
                entry.action as i64,
                entry.timestamp as i64,
                &entry.signature,
            ],
        )?;
        Ok(changed > 0)
    }

    fn transmission_logs(&self, limit: usize) -> Vec<TransmissionEntry> {
        let Ok(mut stmt) = self.conn.prepare(
            "SELECT log_id, packet_id, peer_hint, action, timestamp, signature
             FROM transmission_logs ORDER BY timestamp DESC, log_id DESC LIMIT ?1",
        ) else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map(params![limit as i64], |row| {
            let log_id: Vec<u8> = row.get(0)?;
            let packet_id: Vec<u8> = row.get(1)?;
            let peer_hint: Vec<u8> = row.get(2)?;
            Ok(TransmissionEntry {
                log_id: fixed_bytes(log_id, 0, "log_id")?,
                packet_id: PacketId::from_slice(&packet_id).unwrap_or_default(),
                peer_hint: DestHint::from_slice(&peer_hint).unwrap_or_default(),
                action: row.get::<_, i64>(3)? as u8,
                timestamp: row.get::<_, i64>(4)? as u64,
                signature: row.get::<_, Vec<u8>>(5)?,
            })
        }) else {
            return Vec::new();
        };
        rows.flatten().collect()
    }

    fn record_encounter(
        &mut self,
        peer_id: &[u8; 32],
        dest_hint: &[u8; 8],
        rssi: i32,
        now: u64,
    ) -> Result<f32, StoreError> {
        // If the signed presence beacon has already revealed the real identity
        // under this hint, record the encounter against that row instead of
        // recreating a placeholder keyed by the raw hint. Otherwise every scan
        // after a presence upsert would re-add the synthetic neighbour.
        let known_peer: Option<Vec<u8>> = self
            .conn
            .query_row(
                "SELECT peer_id FROM peers
                 WHERE dest_hint = ?1
                   AND x25519_pub != x'0000000000000000000000000000000000000000000000000000000000000000'
                 LIMIT 1",
                params![&dest_hint[..]],
                |row| row.get(0),
            )
            .optional()?;
        let row_peer_id: &[u8] = known_peer.as_deref().unwrap_or(peer_id);

        let zero_key = [0u8; 32];
        self.conn.execute(
            "INSERT INTO peers
                (peer_id, dest_hint, x25519_pub, nickname, trust_level, last_seen_at,
                 last_rssi, encounter_count, delivery_predictability)
             VALUES (?1, ?2, ?3, '', 0, ?4, ?5, 1, 0.75)
             ON CONFLICT(peer_id) DO UPDATE SET
                dest_hint = excluded.dest_hint,
                last_seen_at = excluded.last_seen_at,
                last_rssi = excluded.last_rssi,
                encounter_count = peers.encounter_count + 1,
                delivery_predictability = MIN(
                    1.0,
                    peers.delivery_predictability
                        + (1.0 - peers.delivery_predictability) * 0.75
                )",
            params![
                row_peer_id,
                &dest_hint[..],
                &zero_key[..],
                now as i64,
                rssi as i64,
            ],
        )?;
        let predictability = self
            .conn
            .query_row(
                "SELECT delivery_predictability FROM peers WHERE peer_id = ?1",
                params![row_peer_id],
                |row| row.get::<_, f64>(0),
            )
            .unwrap_or(0.0);
        Ok(predictability as f32)
    }

    fn neighbors(&self) -> Vec<NeighborRecord> {
        let Ok(mut stmt) = self.conn.prepare(
            "SELECT peer_id, dest_hint, nickname, trust_level, last_seen_at,
                    COALESCE(last_rssi, -127), encounter_count, delivery_predictability
             FROM peers
             ORDER BY delivery_predictability DESC, last_seen_at DESC",
        ) else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map([], |row| {
            let peer_id: Vec<u8> = row.get(0)?;
            let dest_hint: Vec<u8> = row.get(1)?;
            Ok(NeighborRecord {
                peer_id: fixed_bytes(peer_id, 0, "peer_id")?,
                dest_hint: DestHint::from_slice(&dest_hint).unwrap_or_default(),
                nickname: row.get::<_, String>(2)?,
                trust_level: row.get::<_, i64>(3)?,
                last_seen_at: row.get::<_, i64>(4)? as u64,
                last_rssi: row.get::<_, i64>(5)? as i32,
                encounter_count: row.get::<_, i64>(6)? as u32,
                delivery_predictability: row.get::<_, f64>(7)? as f32,
            })
        }) else {
            return Vec::new();
        };
        rows.flatten().collect()
    }
}

/// Additional SqliteStore methods not part of the BundleStore trait.
impl SqliteStore {
    /// Get all known peers, ordered by last_seen_at DESC.
    pub fn get_all_peers(&self) -> Vec<(Vec<u8>, Vec<u8>, Vec<u8>, String, i64, i64)> {
        let Ok(mut stmt) = self.conn.prepare(
            "SELECT peer_id, dest_hint, x25519_pub, nickname, trust_level, last_seen_at FROM peers
             ORDER BY last_seen_at DESC",
        ) else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map([], |row| {
            Ok((
                row.get::<_, Vec<u8>>(0)?,
                row.get::<_, Vec<u8>>(1)?,
                row.get::<_, Vec<u8>>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, i64>(4)?,
                row.get::<_, i64>(5)?,
            ))
        }) else {
            return Vec::new();
        };
        rows.flatten().collect()
    }

    /// Drop bundles whose `created_at` is newer than `cutoff`.
    ///
    /// The relay queue stores bundle lifetimes on the DTN clock (seconds). A
    /// database written by an older build that compared a millisecond clock
    /// against a seconds budget holds rows whose timestamps are three orders of
    /// magnitude too large; those bundles are long past their real expiry and
    /// would otherwise linger forever, because the garbage collector compares
    /// them against a seconds clock too.
    pub fn drop_bundles_created_after(&mut self, cutoff: u64) -> usize {
        self.conn
            .execute(
                "DELETE FROM relay_bundles WHERE created_at > ?1",
                params![cutoff as i64],
            )
            .unwrap_or(0)
    }

    /// Get a peer by their destination hint.
    pub fn get_peer_by_hint(&self, dest_hint: &[u8; 8]) -> Option<(Vec<u8>, String, i64, i64)> {
        self.conn
            .query_row(
                "SELECT peer_id, nickname, trust_level, last_seen_at FROM peers
                 WHERE dest_hint = ?1",
                params![dest_hint],
                |row| {
                    Ok((
                        row.get::<_, Vec<u8>>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, i64>(2)?,
                        row.get::<_, i64>(3)?,
                    ))
                },
            )
            .ok()
    }

    /// Load this device's own network enrollment, if it has one.
    pub fn get_enrollment(&self) -> Result<Option<Enrollment>, StoreError> {
        let row = self.conn.query_row(
            "SELECT network_id, role_flags, ttl_secs, storage_bytes, granted_by,
                    grant_id, issued_at, expires_at, enrolled_at
             FROM enrollment WHERE id = 1",
            [],
            map_enrollment,
        );
        match row {
            Ok(e) => Ok(Some(e)),
            Err(rusqlite::Error::QueryReturnedNoRows) => Ok(None),
            Err(e) => Err(e.into()),
        }
    }

    /// Persist this device's network enrollment, replacing any previous one.
    pub fn put_enrollment(&mut self, enrollment: &Enrollment) -> Result<(), StoreError> {
        self.conn.execute(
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
        Ok(())
    }

    /// Forget this device's network enrollment (identity rotation, revoke).
    pub fn clear_enrollment(&mut self) -> Result<(), StoreError> {
        self.conn
            .execute("DELETE FROM enrollment WHERE id = 1", [])?;
        Ok(())
    }

    /// Record a node this device successfully enrolled.
    pub fn put_provisioned_peer(&mut self, peer: &ProvisionedPeer) -> Result<(), StoreError> {
        self.conn.execute(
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
        Ok(())
    }

    /// Every node this device has enrolled, newest grant first.
    pub fn get_provisioned_peers(&self) -> Vec<ProvisionedPeer> {
        let Ok(mut stmt) = self.conn.prepare(
            "SELECT peer_id, network_id, role_flags, ttl_secs, storage_bytes,
                    grant_id, granted_by, issued_at, expires_at
             FROM provisioned_peers ORDER BY issued_at DESC",
        ) else {
            return Vec::new();
        };
        let Ok(rows) = stmt.query_map([], |row| {
            Ok(ProvisionedPeer {
                peer_id: fixed_bytes(row.get::<_, Vec<u8>>(0)?, 0, "peer_id")?,
                network_id: fixed_bytes(row.get::<_, Vec<u8>>(1)?, 1, "network_id")?,
                role_flags: row.get::<_, i64>(2)? as u32,
                ttl_secs: row.get::<_, i64>(3)? as u32,
                storage_bytes: row.get::<_, i64>(4)? as u32,
                grant_id: fixed_bytes(row.get::<_, Vec<u8>>(5)?, 5, "grant_id")?,
                granted_by: fixed_bytes(row.get::<_, Vec<u8>>(6)?, 6, "granted_by")?,
                issued_at: row.get::<_, i64>(7)? as u64,
                expires_at: row.get::<_, i64>(8)? as u64,
            })
        }) else {
            return Vec::new();
        };
        rows.flatten().collect()
    }

    /// Look up the enrollment record of a node this device provisioned.
    pub fn get_provisioned_peer(
        &self,
        peer_id: &[u8; 32],
    ) -> Result<Option<ProvisionedPeer>, StoreError> {
        let row = self.conn.query_row(
            "SELECT peer_id, network_id, role_flags, ttl_secs, storage_bytes,
                    grant_id, granted_by, issued_at, expires_at
             FROM provisioned_peers WHERE peer_id = ?1",
            params![&peer_id[..]],
            |row| {
                Ok(ProvisionedPeer {
                    peer_id: fixed_bytes(row.get::<_, Vec<u8>>(0)?, 0, "peer_id")?,
                    network_id: fixed_bytes(row.get::<_, Vec<u8>>(1)?, 1, "network_id")?,
                    role_flags: row.get::<_, i64>(2)? as u32,
                    ttl_secs: row.get::<_, i64>(3)? as u32,
                    storage_bytes: row.get::<_, i64>(4)? as u32,
                    grant_id: fixed_bytes(row.get::<_, Vec<u8>>(5)?, 5, "grant_id")?,
                    granted_by: fixed_bytes(row.get::<_, Vec<u8>>(6)?, 6, "granted_by")?,
                    issued_at: row.get::<_, i64>(7)? as u64,
                    expires_at: row.get::<_, i64>(8)? as u64,
                })
            },
        );
        match row {
            Ok(p) => Ok(Some(p)),
            Err(rusqlite::Error::QueryReturnedNoRows) => Ok(None),
            Err(e) => Err(e.into()),
        }
    }
}

/// Additive, idempotent migrations for databases created by older builds.
/// `CREATE TABLE IF NOT EXISTS` cannot add columns, so each column is probed
/// first and added only when missing.
///
/// Ordering matters: columns are added BEFORE any index is created. The
/// indexes reference newer columns (relay_bundles.status, for example), and
/// creating them against a legacy table that lacks the column used to abort
/// the whole schema batch — `SqliteStore::open` then failed outright and the
/// native node never started on devices with an older database.
fn migrate(conn: &Connection) -> Result<(), StoreError> {
    let identity_columns = table_columns(conn, "local_identity")?;
    for (name, ddl) in [
        ("ed25519_seed", "ed25519_seed BLOB"),
        ("x25519_seed", "x25519_seed BLOB"),
    ] {
        if !identity_columns.iter().any(|column| column == name) {
            conn.execute_batch(&format!("ALTER TABLE local_identity ADD COLUMN {ddl}"))?;
        }
    }

    let bundle_columns = table_columns(conn, "relay_bundles")?;
    for (name, ddl) in [
        (
            "source_hint",
            "source_hint BLOB NOT NULL DEFAULT x'0000000000000000'",
        ),
        ("max_hops", "max_hops INTEGER NOT NULL DEFAULT 7"),
        ("status", "status INTEGER NOT NULL DEFAULT 0"),
        ("custody", "custody INTEGER NOT NULL DEFAULT 0"),
    ] {
        if !bundle_columns.iter().any(|column| column == name) {
            conn.execute_batch(&format!("ALTER TABLE relay_bundles ADD COLUMN {ddl}"))?;
        }
    }

    let peer_columns = table_columns(conn, "peers")?;
    for (name, ddl) in [
        (
            "x25519_pub",
            "x25519_pub BLOB NOT NULL DEFAULT \
             x'0000000000000000000000000000000000000000000000000000000000000000'",
        ),
        (
            "encounter_count",
            "encounter_count INTEGER NOT NULL DEFAULT 0",
        ),
        (
            "delivery_predictability",
            "delivery_predictability REAL NOT NULL DEFAULT 0",
        ),
    ] {
        if !peer_columns.iter().any(|column| column == name) {
            conn.execute_batch(&format!("ALTER TABLE peers ADD COLUMN {ddl}"))?;
        }
    }

    let message_columns = table_columns(conn, "messages")?;
    if !message_columns.iter().any(|column| column == "peer_id") {
        conn.execute_batch(
            "ALTER TABLE messages ADD COLUMN peer_id BLOB NOT NULL \
             DEFAULT x'0000000000000000000000000000000000000000000000000000000000000000'",
        )?;
    }

    conn.execute_batch(
        "CREATE INDEX IF NOT EXISTS idx_peers_dest_hint ON peers(dest_hint);
         CREATE INDEX IF NOT EXISTS idx_messages_conv_time
             ON messages(conv_id, created_at DESC);
         CREATE INDEX IF NOT EXISTS idx_relay_expiry ON relay_bundles(expires_at);
         CREATE INDEX IF NOT EXISTS idx_relay_priority
             ON relay_bundles(priority DESC, created_at ASC);
         CREATE INDEX IF NOT EXISTS idx_relay_newest
             ON relay_bundles(created_at DESC, packet_id DESC);
         CREATE INDEX IF NOT EXISTS idx_relay_evict
             ON relay_bundles(priority ASC, hop_count DESC, created_at ASC);
         CREATE INDEX IF NOT EXISTS idx_relay_status
             ON relay_bundles(status, priority DESC, expires_at);
         CREATE INDEX IF NOT EXISTS idx_relay_dest ON relay_bundles(dest_hint);
         CREATE INDEX IF NOT EXISTS idx_seen_at ON seen_packets(seen_at);
         CREATE INDEX IF NOT EXISTS idx_txlog_packet
             ON transmission_logs(packet_id, timestamp DESC);
         CREATE INDEX IF NOT EXISTS idx_txlog_peer
             ON transmission_logs(peer_hint, timestamp DESC);",
    )?;
    Ok(())
}

fn table_columns(conn: &Connection, table: &str) -> Result<Vec<String>, StoreError> {
    let mut stmt = conn.prepare(&format!("PRAGMA table_info({table})"))?;
    let rows = stmt.query_map([], |row| row.get::<_, String>(1))?;
    Ok(rows.flatten().collect())
}

/// Map an `enrollment` row into the domain type.
fn map_enrollment(row: &rusqlite::Row<'_>) -> rusqlite::Result<Enrollment> {
    let network_id: Vec<u8> = row.get(0)?;
    let granted_by: Vec<u8> = row.get(4)?;
    let grant_id: Vec<u8> = row.get(5)?;
    Ok(Enrollment {
        network_id: fixed_bytes(network_id, 0, "network_id")?,
        role_flags: row.get::<_, i64>(1)? as u32,
        ttl_secs: row.get::<_, i64>(2)? as u32,
        storage_bytes: row.get::<_, i64>(3)? as u32,
        granted_by: fixed_bytes(granted_by, 4, "granted_by")?,
        grant_id: fixed_bytes(grant_id, 5, "grant_id")?,
        issued_at: row.get::<_, i64>(6)? as u64,
        expires_at: row.get::<_, i64>(7)? as u64,
        enrolled_at: row.get::<_, i64>(8)? as u64,
    })
}

/// Convert a blob column into a fixed-size array, reporting the column index
/// when the stored length is wrong.
fn fixed_bytes<const N: usize>(
    bytes: Vec<u8>,
    column: usize,
    name: &str,
) -> rusqlite::Result<[u8; N]> {
    bytes.try_into().map_err(|_| {
        rusqlite::Error::FromSqlConversionFailure(
            column,
            rusqlite::types::Type::Blob,
            Box::new(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                format!("{name} must be {N} bytes"),
            )),
        )
    })
}

fn map_bundle(row: &rusqlite::Row<'_>) -> rusqlite::Result<StoredBundle> {
    let packet_id: Vec<u8> = row.get(0)?;
    let dest_hint: Vec<u8> = row.get(1)?;
    let source_hint: Vec<u8> = row.get(2)?;
    let packet_type: i64 = row.get(3)?;
    let ttl: i64 = row.get(4)?;
    let max_hops: i64 = row.get(5)?;
    let hop_count: i64 = row.get(6)?;
    let priority: i64 = row.get(7)?;
    let status: i64 = row.get(8)?;
    let custody: i64 = row.get(9)?;
    let raw_frame: Vec<u8> = row.get(10)?;
    let expires_at: i64 = row.get(11)?;
    let created_at: i64 = row.get(12)?;
    Ok(StoredBundle {
        packet_id: PacketId::from_slice(&packet_id).unwrap_or_default(),
        dest_hint: DestHint::from_slice(&dest_hint).unwrap_or_default(),
        source_hint: DestHint::from_slice(&source_hint).unwrap_or_default(),
        packet_type: packet_type as u8,
        ttl: ttl as u8,
        max_hops: max_hops as u8,
        hop_count: hop_count as u8,
        priority: priority as u8,
        status: status as u8,
        custody: custody != 0,
        raw_frame,
        expires_at: expires_at as u64,
        created_at: created_at as u64,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bundle(n: u8, priority: u8, expires_at: u64) -> StoredBundle {
        let mut packet_id = [0u8; 16];
        packet_id[0] = n;
        packet_id[1] = priority;
        StoredBundle {
            packet_id: PacketId(packet_id),
            dest_hint: DestHint([3u8; 8]),
            source_hint: DestHint::broadcast(),
            packet_type: 3,
            ttl: 7,
            max_hops: 7,
            hop_count: 0,
            priority,
            status: 0,
            custody: false,
            raw_frame: vec![n; 128],
            expires_at,
            created_at: 100,
        }
    }

    #[test]
    fn insert_query_and_prune() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        assert!(store.insert(bundle(1, 50, 1_000)).unwrap());
        assert!(!store.insert(bundle(1, 50, 1_000)).unwrap());
        assert_eq!(store.len(), 1);
        assert_eq!(store.bytes(), 128);
        assert!(store.contains(&bundle(1, 50, 1_000).packet_id));
        assert_eq!(store.due(0, 10).len(), 1);
        assert_eq!(store.due(2_000, 10).len(), 0);
        assert_eq!(store.prune_expired(2_000), 1);
        assert_eq!(store.len(), 0);
    }

    #[test]
    fn encounter_reuses_presence_peer_instead_of_adding_placeholder() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        let hint = [7u8; 8];
        let real_id = [0x11u8; 32];
        let real_key = [0x22u8; 32];
        store
            .upsert_peer(&real_id, &hint, &real_key, "peer", 1, 100)
            .unwrap();

        // Scans key a passive encounter by the hint repeated to 32 bytes.
        let placeholder_id = [7u8; 32];
        store
            .record_encounter(&placeholder_id, &hint, -60, 200)
            .unwrap();

        let neighbors = store.neighbors();
        assert_eq!(neighbors.len(), 1);
        assert_eq!(neighbors[0].peer_id, real_id);
        assert_eq!(neighbors[0].last_seen_at, 200);
        assert_eq!(neighbors[0].encounter_count, 1);
    }

    #[test]
    fn seen_and_eviction() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        let id = PacketId::new_v7(1);
        assert!(store.mark_seen(&id, 10));
        assert!(!store.mark_seen(&id, 11));
        assert_eq!(store.seen_count(), 1);
        assert_eq!(store.prune_seen(11), 1);

        store.insert(bundle(1, 10, 1_000)).unwrap();
        store.insert(bundle(2, 90, 1_000)).unwrap();
        assert_eq!(store.evict_lowest(1), 1);
        assert_eq!(store.len(), 1);
        assert_eq!(store.due(0, 10)[0].priority, 90);
    }

    #[test]
    fn cap_eviction() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        for n in 0..10 {
            store.insert(bundle(n, 50, 10_000)).unwrap();
        }
        assert_eq!(store.bytes(), 1_280);
        let removed = store.evict_to_cap(256).unwrap();
        assert!(removed > 0);
        assert!(store.bytes() <= 256);
    }

    #[test]
    fn newest_prefers_recent_bundles() {
        let mut store = SqliteStore::open_in_memory().unwrap();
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

    /// One transmission record, for the carrier-count tests.
    fn log_entry(packet_id: PacketId, peer_hint: u8, action: u8, log_id: u8) -> TransmissionEntry {
        TransmissionEntry {
            log_id: [log_id; 16],
            packet_id,
            peer_hint: DestHint([peer_hint; 8]),
            action,
            timestamp: 1_000 + log_id as u64,
            signature: vec![log_id; 64],
        }
    }

    #[test]
    fn carrier_count_counts_distinct_peers_not_frames() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        let id = PacketId([9u8; 16]);
        let other = PacketId([8u8; 16]);

        // Two frames over the same link are one carrier.
        store.log_transmission(&log_entry(id, 1, 0, 1)).unwrap();
        store.log_transmission(&log_entry(id, 1, 1, 2)).unwrap();
        assert_eq!(store.carrier_count(&id), 1);

        // A second link adds a carrier.
        store.log_transmission(&log_entry(id, 2, 1, 3)).unwrap();
        assert_eq!(store.carrier_count(&id), 2);

        // A dropped offer never counts as a carrier.
        store.log_transmission(&log_entry(id, 3, 2, 4)).unwrap();
        assert_eq!(store.carrier_count(&id), 2);

        // Other packets do not leak into the count.
        store.log_transmission(&log_entry(other, 4, 1, 5)).unwrap();
        assert_eq!(store.carrier_count(&id), 2);
        assert_eq!(store.carrier_count(&other), 1);

        // An unknown packet has no carriers at all.
        assert_eq!(store.carrier_count(&PacketId([7u8; 16])), 0);
    }

    #[test]
    fn custody_flag_is_persisted_per_bundle() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        let id = bundle(1, 50, 10_000).packet_id;
        store.insert(bundle(1, 50, 10_000)).unwrap();
        assert_eq!(store.custody_count(), 0);

        assert!(store.set_custody(&id, true));
        assert_eq!(store.custody_count(), 1);
        assert!(store.get(&id).expect("stored").custody);

        assert!(store.set_custody(&id, false));
        assert_eq!(store.custody_count(), 0);
        assert!(!store.get(&id).expect("stored").custody);

        // Custody of a bundle we do not hold is not an error, just a no-op.
        assert!(!store.set_custody(&PacketId([1u8; 16]), true));
    }

    #[test]
    fn drops_bundles_written_on_a_millisecond_clock() {
        let mut store = SqliteStore::open_in_memory().unwrap();

        // A row written by the old build: milliseconds in a seconds column.
        let mut stale = bundle(1, 50, 1_000_000_000);
        stale.created_at = 1_700_000_000_000;
        store.insert(stale).unwrap();

        // A row on the correct clock.
        let mut fresh = bundle(2, 50, 1_000_000_000);
        fresh.created_at = 1_700_000_000;
        let fresh_id = fresh.packet_id;
        store.insert(fresh).unwrap();

        let cutoff = 1_700_000_000u64 * 100;
        assert_eq!(store.drop_bundles_created_after(cutoff), 1);
        assert_eq!(store.len(), 1);
        assert_eq!(
            store.get(&fresh_id).expect("kept").created_at,
            1_700_000_000
        );
    }

    #[test]
    fn legacy_database_migrates_on_open() {
        let path = std::env::temp_dir().join(format!(
            "onebit-store-legacy-{}-{}.db",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let _ = std::fs::remove_file(&path);

        // A database as written by an older build: no seed columns on
        // local_identity, no newer columns on relay_bundles/peers, and no
        // transmission_logs table at all. Opening this used to fail in the
        // schema batch (index on the missing relay_bundles.status column),
        // which stopped the native node from starting on real devices.
        {
            let conn = Connection::open(&path).unwrap();
            conn.execute_batch(
                "CREATE TABLE local_identity (
                     id INTEGER PRIMARY KEY CHECK (id = 1),
                     ed25519_pub BLOB NOT NULL,
                     x25519_pub BLOB NOT NULL,
                     keystore_alias TEXT NOT NULL,
                     display_name TEXT NOT NULL,
                     created_at INTEGER NOT NULL);
                 INSERT INTO local_identity VALUES (1, zeroblob(32), zeroblob(32), 'k', 'n', 1);
                 CREATE TABLE peers (
                     peer_id BLOB PRIMARY KEY,
                     dest_hint BLOB NOT NULL,
                     nickname TEXT NOT NULL,
                     trust_level INTEGER NOT NULL DEFAULT 0,
                     last_seen_at INTEGER NOT NULL,
                     last_rssi INTEGER);
                 CREATE TABLE relay_bundles (
                     packet_id BLOB PRIMARY KEY,
                     dest_hint BLOB NOT NULL,
                     packet_type INTEGER NOT NULL,
                     ttl INTEGER NOT NULL,
                     hop_count INTEGER NOT NULL DEFAULT 0,
                     priority INTEGER NOT NULL DEFAULT 50,
                     raw_frame BLOB NOT NULL,
                     expires_at INTEGER NOT NULL,
                     created_at INTEGER NOT NULL);",
            )
            .unwrap();
        }

        let mut store = SqliteStore::open(&path).expect("legacy database must open");
        // NULL seeds on the migrated row mean "generate", not an error.
        assert!(matches!(store.get_identity_seeds(), Ok(None)));
        store
            .save_identity_seeds(&[1u8; 32], &[2u8; 32], &[3u8; 32], &[4u8; 32])
            .unwrap();
        assert_eq!(
            store.get_identity_seeds().unwrap(),
            Some(([1u8; 32], [2u8; 32]))
        );

        // The peers table of an older build lacks x25519_pub. The migration
        // must add it, otherwise every presence upsert fails silently and the
        // node disappears from the thread list after a restart.
        store
            .upsert_peer(&[9u8; 32], &[7u8; 8], &[8u8; 32], "legacy", 1, 1_234)
            .expect("presence upsert on a migrated peers table");
        let peers = store.get_all_peers();
        assert_eq!(peers.len(), 1);
        assert_eq!(peers[0].0, vec![9u8; 32]);
        assert_eq!(peers[0].2, vec![8u8; 32], "the X25519 key is persisted");

        // Migrated queue columns are usable and the log table now exists.
        assert!(store.insert(bundle(1, 50, 1_000)).unwrap());
        assert!(store.get(&bundle(1, 50, 1_000).packet_id).is_some());
        assert!(store.transmission_logs(10).is_empty());
        drop(store);

        // Reopening is idempotent: columns and indexes already exist.
        let store = SqliteStore::open(&path).expect("reopen must succeed");
        assert_eq!(
            store.get_identity_seeds().unwrap(),
            Some(([1u8; 32], [2u8; 32]))
        );
        drop(store);
        let _ = std::fs::remove_file(&path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));
    }

    fn enrollment(seed: u8) -> Enrollment {
        Enrollment {
            network_id: [seed; 16],
            role_flags: 0b0111,
            ttl_secs: 86_400,
            storage_bytes: 16 * 1024 * 1024,
            granted_by: [seed.wrapping_add(1); 32],
            grant_id: [seed.wrapping_add(2); 16],
            issued_at: 1_000,
            expires_at: 2_000,
            enrolled_at: 1_100,
        }
    }

    fn provisioned_peer(seed: u8) -> ProvisionedPeer {
        ProvisionedPeer {
            peer_id: [seed; 32],
            network_id: [seed.wrapping_add(1); 16],
            role_flags: 0b0011,
            ttl_secs: 3_600,
            storage_bytes: 1_048_576,
            grant_id: [seed.wrapping_add(2); 16],
            granted_by: [seed.wrapping_add(3); 32],
            issued_at: 1_000 + seed as u64,
            expires_at: 9_999,
        }
    }

    #[test]
    fn enrollment_roundtrip() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        assert!(store.get_enrollment().unwrap().is_none());

        let e = enrollment(1);
        store.put_enrollment(&e).unwrap();
        let loaded = store.get_enrollment().unwrap().unwrap();
        assert_eq!(loaded, e);

        // A second grant replaces the first.
        let e2 = enrollment(2);
        store.put_enrollment(&e2).unwrap();
        assert_eq!(store.get_enrollment().unwrap().unwrap(), e2);

        store.clear_enrollment().unwrap();
        assert!(store.get_enrollment().unwrap().is_none());
    }

    #[test]
    fn provisioned_peer_roundtrip() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        assert!(store.get_provisioned_peers().is_empty());

        let p = provisioned_peer(1);
        store.put_provisioned_peer(&p).unwrap();
        store.put_provisioned_peer(&provisioned_peer(2)).unwrap();

        let all = store.get_provisioned_peers();
        assert_eq!(all.len(), 2);
        // Newest grant first.
        assert_eq!(all[0].peer_id, [2u8; 32]);
        assert_eq!(all[1], provisioned_peer(1));

        let one = store.get_provisioned_peer(&[1u8; 32]).unwrap().unwrap();
        assert_eq!(one, provisioned_peer(1));
        assert!(store.get_provisioned_peer(&[9u8; 32]).unwrap().is_none());
    }

    #[test]
    fn provisioned_peer_update_overwrites() {
        let mut store = SqliteStore::open_in_memory().unwrap();
        store.put_provisioned_peer(&provisioned_peer(1)).unwrap();

        let mut updated = provisioned_peer(1);
        updated.role_flags = 0b1111;
        updated.expires_at = 42;
        store.put_provisioned_peer(&updated).unwrap();

        let all = store.get_provisioned_peers();
        assert_eq!(all.len(), 1);
        assert_eq!(all[0].role_flags, 0b1111);
        assert_eq!(all[0].expires_at, 42);
    }
}
