-- Mesh relay schema. Executed on every open; all statements are idempotent.
-- The database is encrypted at rest with SQLCipher (bundled by the vendored
-- libsqlite3-sys build) using a random 256-bit key held only in memory and
-- wrapped by an Android Keystore AES-GCM key. The database file and its
-- WAL/SHM/journal siblings are all encrypted.
--
-- Identity private seeds are NOT stored here. They live in Android
-- Keystore-wrapped storage; the ed25519_seed/x25519_seed columns below exist
-- only so a database from a pre-encryption build can be migrated, and are
-- cleared once the seeds have been moved into protected storage.
--
-- NOTE: indexes are deliberately NOT created here. A database written by an
-- older build may lack columns that newer indexes reference, and failing to
-- create an index must never make the whole open fail. sqlite.rs::migrate
-- adds any missing columns first and creates the indexes afterwards.

CREATE TABLE IF NOT EXISTS local_identity (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    ed25519_pub BLOB NOT NULL,
    x25519_pub BLOB NOT NULL,
    -- Legacy-only: migrated to Keystore-wrapped storage and then NULLed.
    ed25519_seed BLOB,
    x25519_seed BLOB,
    keystore_alias TEXT NOT NULL,
    display_name TEXT NOT NULL,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS peers (
    peer_id BLOB PRIMARY KEY,
    dest_hint BLOB NOT NULL,
    x25519_pub BLOB NOT NULL DEFAULT x'0000000000000000000000000000000000000000000000000000000000000000',
    nickname TEXT NOT NULL,
    trust_level INTEGER NOT NULL DEFAULT 0,
    last_seen_at INTEGER NOT NULL,
    last_rssi INTEGER,
    encounter_count INTEGER NOT NULL DEFAULT 0,
    delivery_predictability REAL NOT NULL DEFAULT 0
);

-- This device's own membership in a mesh network. Exactly one row (id = 1).
-- Absent means the device has never been enrolled.
CREATE TABLE IF NOT EXISTS enrollment (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    network_id BLOB NOT NULL,
    role_flags INTEGER NOT NULL,
    ttl_secs INTEGER NOT NULL,
    storage_bytes INTEGER NOT NULL,
    granted_by BLOB NOT NULL,
    grant_id BLOB NOT NULL,
    issued_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    enrolled_at INTEGER NOT NULL
);

-- Nodes this device successfully enrolled. One row per provisioned peer.
CREATE TABLE IF NOT EXISTS provisioned_peers (
    peer_id BLOB PRIMARY KEY,
    network_id BLOB NOT NULL,
    role_flags INTEGER NOT NULL,
    ttl_secs INTEGER NOT NULL,
    storage_bytes INTEGER NOT NULL,
    grant_id BLOB NOT NULL,
    granted_by BLOB NOT NULL,
    issued_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS conversations (
    conv_id BLOB PRIMARY KEY,
    conv_type INTEGER NOT NULL,
    title TEXT,
    mls_group_state BLOB,
    updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS messages (
    msg_id BLOB PRIMARY KEY,
    conv_id BLOB NOT NULL REFERENCES conversations(conv_id) ON DELETE CASCADE,
    sender_id BLOB NOT NULL,
    -- The other party in the conversation. Outgoing rows keep the recipient
    -- here so the UI can rebuild the thread after a restart, when the sealed
    -- relay bundle no longer reveals who the message was addressed to.
    peer_id BLOB NOT NULL DEFAULT x'0000000000000000000000000000000000000000000000000000000000000000',
    body_text TEXT,
    attachment_path TEXT,
    status INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS relay_bundles (
    packet_id BLOB PRIMARY KEY,
    dest_hint BLOB NOT NULL,
    source_hint BLOB NOT NULL DEFAULT x'0000000000000000',
    packet_type INTEGER NOT NULL,
    ttl INTEGER NOT NULL,
    max_hops INTEGER NOT NULL DEFAULT 7,
    hop_count INTEGER NOT NULL DEFAULT 0,
    priority INTEGER NOT NULL DEFAULT 50,
    status INTEGER NOT NULL DEFAULT 0,
    custody INTEGER NOT NULL DEFAULT 0,
    raw_frame BLOB NOT NULL,
    expires_at INTEGER NOT NULL,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS seen_packets (
    packet_id BLOB PRIMARY KEY,
    seen_at INTEGER NOT NULL
);

-- Append-only accountability log. Each row is signed by the local device, so a
-- node can prove which bundles it handled without trusting the peer.
CREATE TABLE IF NOT EXISTS transmission_logs (
    log_id BLOB PRIMARY KEY,
    packet_id BLOB NOT NULL,
    peer_hint BLOB NOT NULL,
    action INTEGER NOT NULL,
    timestamp INTEGER NOT NULL,
    signature BLOB NOT NULL
);
