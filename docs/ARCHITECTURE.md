# Lattice system architecture

> Protocol, cryptography, routing, persistence, and Android integration.

This document describes the current implementation. For setup instructions, see
the [Android guide](../android/HOW_TO_RUN.md); for security boundaries and threat
considerations, see the [Security model](SECURITY.md).

## Contents

- [Design principles](#design-principles)
- [Component map](#component-map)
- [Message lifecycle](#message-lifecycle)
- [Protocol design decisions](#protocol-design-decisions)
- [Wire format](#wire-format)
- [Sealed envelope](#sealed-envelope)
- [Persistence](#persistence)
- [Routing and synchronization](#routing-and-synchronization)
- [Android integration](#android-integration)
- [Scalability considerations](#scalability-considerations)
- [Current architectural limits](#current-architectural-limits)

## Design principles

1. **Internet independence is a baseline, not a fallback.** Direct BLE and delayed
   delivery share the same sealed-message pipeline.
2. **Relays handle ciphertext, not plaintext.** Mutable routing information stays
   outside the envelope; identities and message content stay inside it.
3. **Delivery is explicit.** Custody, acknowledgements, age expiry, and hop limits
   are represented instead of being hidden behind a generic “offline” label.
4. **The core remains platform-neutral.** Rust owns protocol and routing behavior;
   Android owns radio lifecycle, permissions, and presentation.
5. **Evaluation is reproducible.** The simulator executes the real core with a
   seeded contact schedule and traffic generator.

## Component map

| Component | Responsibility |
| --- | --- |
| `crates/protocol` | Outer-frame codec, UUIDv7 packet IDs, fragmentation, layered Bloom filters, and sync summaries |
| `crates/crypto` | Ed25519/X25519 identity, key agreement, signatures, and sealed-sender encryption |
| `crates/store` | `BundleStore` abstraction, in-memory backend, atomic `StoreOp` batches, and SQLCipher repository |
| `crates/dtn` | Epidemic routing, anti-entropy, deduplication, priority aging, per-link limits, custody, and eviction |
| `crates/sim` | Deterministic multi-node simulation and delivery/latency metrics |
| `crates/ffi` | Plain C ABI exposing the mesh node, with panic boundaries, fail-closed locking, bounded inputs, fragmentation reassembly, and profile sign/verify exports |
| `android/` | Compose UI, Android permissions, BLE central/peripheral roles, foreground lifecycle, and JNA bridge |
| `showcase/` | Static product showcase source (fonts and HTML mockup) |
| `docs/screenshots/` | Original device screenshots used in the README and guides |

The Android app calls `libonebit_ffi.so` through JNA. The internal package and
native-library names are retained for compatibility; the product name is Lattice.

## Message lifecycle

### Direct delivery

1. The composer submits text to the Android foreground service.
2. The Rust node creates a packet ID and seals the inner message for the recipient.
3. The protocol layer fragments the frame for the negotiated link budget.
4. Android writes fragments through the active peer's serialized GATT queue.
5. The recipient reassembles, authenticates, decrypts, and stores the message.
6. The recipient queues a deterministic delivery receipt and returns it on the
   same BLE link whenever ingest delivers an acknowledgement-requiring message.
7. The originating UI changes from awaiting receipt to **Delivered** only after
   that acknowledgement arrives. The receipt also remains in the store for the
   normal anti-entropy path if the immediate link write fails.

In the v2.4.1 source, durable delivery, message insert, packet
status, authenticated seen-ID, custody, transmission-log, queued-receipt,
receipt-confirmation, and local-send mutations are expressed as `StoreOp`
batches and applied atomically in one SQLite transaction (`apply_atomic`).
Conflicts or storage errors roll back the whole batch; router mutators return
errors and restore limiter state on failure, and FFI returns failure instead of
partial success. This hardens local bookkeeping without changing the transport
acknowledgement semantics.

### Store-and-forward delivery

1. If no suitable direct route exists, the bundle enters local custody.
2. During a contact, peers exchange summaries of bundle IDs they already hold.
3. Missing bundles are transferred within contact, priority, and rate budgets.
4. Each relay stores ciphertext and forwards it during later encounters.
5. The recipient eventually acknowledges delivery; bundles expire by age or hop
   budget if delivery does not occur.

A relay can assist delivery without receiving the sender identity or message body
in plaintext. Outer-header metadata remains visible, as described in the
[Security model](SECURITY.md#metadata-and-traffic-analysis).

## Protocol design decisions

The implementation deliberately departs from the original design in four areas
where the initial specification conflicted with relay behavior or platform limits.

### 1. Signatures belong inside the sealed message

Relays mutate `ttl` and `hop_count`. Signing the mutable outer header would break
verification after the first hop. A 64-byte Ed25519 signature is also too large to
attach to every small BLE fragment.

Lattice therefore signs the inner message, which only the recipient verifies.

### 2. Routing and message secrecy use separate layers

The outer header is relay-visible and mutable. The inner envelope is opaque,
signed, and encrypted. Associated data binds the ciphertext to the relevant packet
identity and routing context without exposing plaintext to relays.

### 3. Bloom summaries grow in layers

A single 256-byte Bloom filter holds only approximately 214 IDs at a 1% false-
positive rate. Lattice appends layers instead of discarding older ones, avoiding
false negatives while keeping the false-positive rate bounded. A periodic probe
prevents a permanent false-positive block.

### 4. Bundles expire by age as well as hops

A delay-tolerant bundle may wait for hours between contacts. Hop count alone cannot
expire stale data, so every bundle also carries a creation time and is collected
after its lifetime elapses.

## Wire format

Every outer frame starts with a 40-byte header followed by an opaque payload.
Multi-byte integer encoding is implemented by the protocol codec.

| Offset | Field | Size | Purpose |
| ---: | --- | ---: | --- |
| 0 | `magic` | 1 byte | Frame marker (`0xB7`) |
| 1 | `version` | 1 byte | Protocol version |
| 2 | `type` | 1 byte | Packet type |
| 3 | `flags` | 1 byte | Frame flags |
| 4 | `ttl` | 1 byte | Remaining hop budget |
| 5 | `hop_count` | 1 byte | Traversed-hop counter |
| 6 | `payload_len` | 2 bytes | Payload length |
| 8 | `packet_id` | 16 bytes | UUIDv7 packet identifier |
| 24 | `dest_hint` | 8 bytes | BLAKE3-derived recipient hint |
| 32 | `created_at` | 8 bytes | Creation timestamp |
| 40 | `payload` | Variable | Sealed message, presence, sync, or receipt payload |

### Packet types

| Value | Type | Purpose |
| ---: | --- | --- |
| `0x01` | Presence | Signed peer-discovery information |
| `0x02` | Bloom sync | Anti-entropy summary exchange |
| `0x03` | Direct | Recipient-sealed direct message |
| `0x04` | Group | Mesh group/broadcast payload |
| `0x05` | Receipt | Delivery acknowledgement |
| `0x06` | Wi-Fi handshake | Bulk-transport negotiation |

### Fragment budget

The payload budget is derived from the negotiated MTU rather than an assumed
constant. For example, at an MTU of 185:

```text
185 - 3-byte ATT overhead - 40-byte outer header = 142 payload bytes
```

A 1 KiB message therefore requires approximately eight fragments before any
additional payload overhead is considered. Android serializes writes per peer so
fragments cannot interleave with another outbound write on the same link.

### Rich chat payloads and fragmentation

Plain text messages keep the original unprefixed wire format. Rich chat content
is encoded by `LatticePayload` as `LATTICE2:` followed by compact JSON with one
of six types: `text` (escaped plain text that happens to begin with the prefix),
`photo` (local media ID, compact base64 JPEG thumbnail, dimensions, optional
caption), `gif` (built-in catalog ID), `loc` (latitude, longitude, current/live
flag, optional live ID, expiry and label), `live` (live-location update with
target ID and coordinates), and `react` (target message ID, emoji, removal flag).
Unknown types, malformed JSON, and unframed legacy bodies decode safely to plain
text, and control envelopes (`live`, `react`) are excluded from chat-list
previews and threads.

Because a sealed envelope carrying a photo thumbnail or location easily exceeds
one BLE write, `onebit_mesh_node_send_direct_message` accepts a `max_payload`
budget. Android passes the negotiated ATT usable MTU minus the 40-byte outer
header (minimum 32 bytes), or 185 MTU when no link is up; `0` preserves the
legacy single-frame path. Larger payloads are split by `mesh_protocol::fragment`
into `IS_FRAGMENT` frames carrying the original header fields and creation time.
On receipt, non-BloomSync/non-Provisioning fragment frames are reassembled per
peer in the FFI reassembler; when complete, the original header is rebuilt
(`IS_FRAGMENT` cleared, original `hop_count` restored) and passed to
`router.ingest`, so sealing, routing, custody, and acknowledgement semantics are
unchanged. In the v2.4.1 source, reassembly is bounded by
`ReassemblyLimits`: an aggregate data-plus-metadata byte cap, a per-message
metadata cap bounded by `min(max_bytes, 1 MiB)`, `MAX_FRAGMENTS = 4096`, and by
default 16 pending messages per origin peer and 64 globally. Each partial message
is bound to its originating link `PeerId`; a fragment arriving from a different
peer is rejected with `PeerMismatch`, and `prune` reclaims all data and metadata
accounting. The FFI layer derives that origin from the link address. Stored
bundles offered for forwarding are re-fragmented to a
conservative 140-byte payload budget by `fragment_link_frame`, and Bloom sync
summaries subtract the 40-byte header from the negotiated MTU.

## Sealed envelope

Conceptually, the inner plaintext has the following layout:

```text
signature(64) || version || sender_ed(32) || sender_x(32) ||
recipient_x(32) || created_at(8) || content_type(1) ||
body_len(4) || body
```

It is encrypted using ChaCha20-Poly1305 with packet-specific associated data:

```text
ciphertext = AEAD(
  inner_plaintext,
  aad = packet_id || dest_hint || packet_type
)
```

### Cryptographic properties

- **Confidentiality:** the inner message is encrypted for the recipient.
- **Integrity and authenticity:** the AEAD authenticates ciphertext and associated
  data; the enclosed Ed25519 signature authenticates the sender's inner message.
- **Recipient binding:** the recipient is checked inside the ciphertext, preventing
  a valid envelope from simply being replayed to a different device.
- **Header binding:** the signature scope and AEAD associated data include the
  relevant packet identifiers, so a relay cannot rebind ciphertext arbitrarily.

The key schedule uses X25519 with a fresh ephemeral sender key per envelope and
the recipient's static key, followed by BLAKE3 key derivation. Each envelope
also generates a random 96-bit ChaCha20-Poly1305 nonce from `OsRng`. Exact
validation rules are implemented in `crates/crypto` and exercised by the
workspace tests.

The envelope has no session ratchet and no forward secrecy: the recipient's
static X25519 key and the sender's long-term Ed25519 key remain the trust
anchors, so compromise of an identity seed exposes captured traffic addressed to
that identity. Destinations commit outer packet IDs to `seen_packets` only after
the sealed envelope authenticates, for the same retention window as relay
bundles (`max_bundle_age_secs`); relays use a bounded in-memory seen cache that
is never persisted and is pruned on TTL. This suppresses duplicates but is not
a cryptographic anti-replay or anti-flooding mechanism. There is no revocation
or key-transparency protocol.

## Persistence

`crates/store/schema.sql` defines the production schema and is executed
idempotently on every open; `SqliteStore` also applies additive `ALTER TABLE`
migrations for older databases. The store uses bundled SQLCipher (via the vendored
`libsqlite3-sys` with LibTomCrypt, no OpenSSL or system SQLite required):

- opens the app-private database `databases/mesh_relay.db` with a caller-supplied
  256-bit raw key (SQLCipher raw-key syntax `PRAGMA key = "x'...'"`);
- the raw key is never persisted in the database; it is wrapped by an Android
  Keystore AES-GCM key (StrongBox where API 28+ and available, TEE fallback
  otherwise) and the encrypted blob is stored in app-private SharedPreferences;
- identity private seeds (Ed25519 and X25519) are **never stored in the database**;
  they are likewise wrapped by the Keystore key and stored in SharedPreferences;
- enables `journal_mode=WAL`, `synchronous=NORMAL`, `temp_store=MEMORY`, and
  `foreign_keys=ON` for every connection (these pragmas are connection-scoped),
  plus a 5-second busy timeout;
- keeps `relay_bundles` under a byte cap by evicting low-priority, older bundles;
- prunes `seen_packets` using the same retention horizon as bundles; and
- preserves recipient messages separately from transient relay custody where the
  schema requires it.

**The entire database is encrypted at rest, including WAL and journal files.**
Opening the database without the correct key fails with `StoreError::InvalidKey`.
Legacy plaintext databases are migrated in-place on first open with the new key:
the plaintext file is exported via SQLCipher's `sqlcipher_export()` into a fresh
encrypted file, verified by `PRAGMA integrity_check`, then atomically swapped in.
The plaintext file and its `-wal`/`-shm`/`-journal` siblings are deleted.
Legacy `ed25519_seed`/`x25519_seed` columns are extracted once during migration,
moved to Keystore-wrapped storage, and then cleared (`NULL`).

In the v2.4.1 source, `StoreOp` batches commit in a single SQLite
transaction and roll back as a unit on storage error or conflict; other profile,
group, chat-metadata, media, and SharedPreferences updates that span stores remain
non-atomic.

### Identity persistence, recovery, and crash behavior

- On first run Android generates an Ed25519/X25519 pair in `KeystoreHelper`,
  wraps the raw seeds with the Keystore AES-GCM key, and passes them to
  `onebit_mesh_node_open_with_seeds(ed_seed, x_seed, ...)`; the public keys are
  written to `local_identity` and the seeds never enter the database. On later
  opens Android unwraps the seeds from Keystore and passes them the same way;
  the database stores only public keys. `onebit_mesh_node_load_identity` exports
  the node's current seeds once for recovery-code display and Keystore capture.
- A pre-encryption database is opened via `onebit_mesh_node_open_with_key`:
  Rust migrates the plaintext file, uses any legacy seeds found in the old
  schema, and Android immediately wraps those seeds before calling
  `onebit_mesh_node_clear_legacy_identity` to NULL the legacy columns. The same
  keyed open also supports first-run generation for non-Android callers/tests;
  Android itself supplies seeds on first run.
- If a database already has a `local_identity` row but no protected seeds exist
  in Keystore, open fails (null native handle) and the service refuses to
  silently mint a replacement identity. Recovery requires **Restore keys** or
  an explicit **Reset identity**.
- Android reset/restore tears down BLE/GATT state, stops the node, and calls
  `IdentityChangeWipe.wipe`: it removes `mesh_relay.db` and its `-wal`, `-shm`,
  and `-journal` siblings; clears known and discovered `lattice_`/`mesh_`
  SharedPreferences and deletes `.xml.bak`/`.xml.tmp` sidecars; clears
  `filesDir`, `cacheDir`, `externalCacheDir`, and `noBackupFilesDir`
  recursively; and clears all wrapped Keystore blobs and deletes the
  wrapping-key alias. Only `lattice_profile/onboarded_v2` is preserved. The node
  then rebuilds with restored seeds for recovery, or fresh seeds generated and
  wrapped before opening for reset; the database key is wrapped on the next
  open. If the wipe reports failure, the service refuses to rebuild, and
  recovery from a crash mid-rebuild requires the saved recovery code.
- Recovery backups in the v2.4.1 source use passphrase-encrypted
  `lattice-key:v2:pbkdf2-sha256-aes-256-gcm:...` codes (PBKDF2-HMAC-SHA256,
  default 120,000 iterations, accepted 10,000–300,000; random 16-byte salt,
  12-byte nonce, AES-256-GCM tag with AAD `lattice-key:v2`); legacy
  `lattice-key:v1:<ed_hex>:<x_hex>` codes remain importable, while malformed
  codes and wrong passphrases leave the identity unchanged.
- Normal process crashes rely on SQLite WAL recovery, and the transactional
  delivery/receipt batches above are atomic within SQLite. Multi-store updates
  spanning SQLite, SharedPreferences, and media files, and the identity
  wipe/rebuild sequence, are not atomic.

On Android, the local profile (name, about line, avatar path, onboarding flag,
and monotonic `profile_revision`) lives in `lattice_profile`; reactions live in
`lattice_reactions`; groups and per-group message logs live in `lattice_groups`
(SharedPreferences); chat photos are stored as app-private JPEGs under
`filesDir/lattice_media`, profile avatars under the profile store, and received
peer avatars under `filesDir/peer_avatars/<ed25519-hex>.jpg`. These local records
support the UI and are not part of the relay protocol; inbound text and rich
payloads still pass through the sealed envelope and the database-backed message
history.

In the v2.4.1 source, profile saves allocate a monotonic revision and
Rust signs/verifies canonical `mesh/profile/v1` bytes (`revision_be64`,
UTF-8 byte-length-prefixed display name and about, and raw decoded photo bytes).
`LatticePeerProfileStore` records accepted `(revision, signature, contentDigest)`
where `contentDigest` is SHA-256 of the canonical signed bytes. Incoming signed
profiles are verified before acceptance and must be strictly newer; bad
signatures, rollback, unsigned downgrade after a signed revision, and history or
content substitution are rejected. Unsigned legacy profiles remain accepted only
while no signed revision is stored. This state is local SharedPreferences with
no key-transparency log or cross-device ordering.

## Routing and synchronization

The current router is epidemic: it does not yet use destination-aware forwarding.
Several controls limit its cost and pathologies.

### Anti-entropy rather than flooding

Peers exchange Bloom summaries of held packet IDs and request only missing
bundles. There is no unrestricted broadcast storm and no per-packet flood timer.

### Fresh-traffic reservation

Twenty-five percent of each contact budget is reserved for the newest bundles.
Without this reservation, a large backlog can permanently starve newly originated
traffic when the candidate window is full.

### Per-link token bucket

A sealed-sender relay cannot reliably rate-limit by claimed source identity.
Airtime is therefore capped per peer connection—240 frames per minute by default.
Buckets are maintained per destination hint and pruned after an idle period.

### Priority aging

Bundles gain one priority point per ten minutes, capped at 255. Older low-priority
traffic eventually outranks newer low-priority traffic rather than waiting forever.

### Deterministic receipts

A receipt ID is derived from the acknowledged packet ID and the acknowledging
node's hint. Repeated acknowledgement of the same packet does not create an
unbounded stream of distinct receipt IDs, and simulations remain reproducible.

Since v2.1.0, `onebit_mesh_node_on_bytes_received` also drains receipts addressed
to the message sender and appends them to the same-link response. This keeps the
wire format unchanged while removing the up-to-30-second delay caused by waiting
for the next BloomSync exchange.

### Age and hop expiry

A bundle expires after 24 hours or when its TTL reaches zero, whichever occurs
first. Expired relay state is eligible for garbage collection.

### False-positive probe

A Bloom hit can be incorrect. Because layers are retained, that error could
otherwise hide a bundle from a peer indefinitely. Each contact re-sends one blocked
bundle on a rotating five-minute schedule, providing an eventual recovery path.

## Android integration

| Layer | Responsibilities |
| --- | --- |
| Compose UI | Onboarding, chats and rich chat, pin/clear/delete and message edit/delete actions, full-screen photos, contact/group info, groups, network, identity backup/restore and recovery dialog, settings, JSON backup/restore, hardened update controls, delivery states, and accessibility |
| Foreground service | Node lifecycle, permissions-aware startup, scan/advertise restart, wake handling, peer state, MTU-sized fragmentation, immediate receipt emission, message notifications, group/profile routing, signed-profile verification/broadcast, identity reset/restore teardown and complete wipe, and UI snapshots |
| BLE transport | Central and peripheral roles, GATT server/client, MTU negotiation, CCCD readiness, per-peer write serialization, fragment reassembly at the FFI boundary, rotating service-data tokens, token/identity duplicate-link reconciliation, and no placeholder peers from scan results |
| JNA bridge | Native-library loading, C function bindings, byte-buffer ownership, `onebit_mesh_node_open` / `onebit_mesh_node_open_with_seeds`, profile sign/verify wrappers, and conversion to Kotlin models |
| Rust mesh node | Identity, beacons, sealed messages, payload fragmentation/reassembly with quotas, transactional bundle custody/receipts, synchronization, and routing |

The advertised primary packet carries the 128-bit Lattice service UUID. In the
v2.4.1 source, the scan response uses a rotating 12-byte service-data
token `BLAKE3("mesh/adv-ephemeral-v2" || dest_hint || process_nonce || epoch)`
with a five-minute epoch, replacing the legacy stable `dest_hint[8] + nonce[4]`
payload within the 31-byte advertising limit. Android deduplicates links by
token within an epoch, reconciles duplicates by signed presence identity,
resolves link origin for fragment reassembly, and never creates placeholder peer
rows from scan results.

### Android identity, groups, and updater integration

- **Identity & keys:** `LatticeApp` exposes `loadIdentitySeeds()` + `RecoveryCode`
  for **Backup keys** and calls `MeshForegroundService.restoreIdentity()` for
  **Restore keys**; `MeshNodeWrapper` binds the restore FFI for all three packaged
  ABIs. In the v2.4.1 source, backups use a user passphrase and the v2 envelope
  (legacy v1 import remains), and the restore dialog warns that restoring
  replaces the identity and wipes identity-scoped preferences, media, peers,
  trust state, and queued bundles while preserving `onboarded_v2`.
- **Groups and profiles:** `LatticeApp` seals `groupcreate` when a group is
  created and seals one `groupchat` per known member when a message is sent;
  `MeshForegroundService` auto-creates member-side groups from those envelopes,
  stores only the unwrapped inner body in the group thread, verifies signed
  profile revisions before acceptance, and materialises incoming profile avatars
  under `filesDir/peer_avatars`. Group records live in SharedPreferences
  (`lattice_groups`), not the SQLite DB.
- **Updater:** `UpdateManager` in the app process handles the manifest/download/
  verification state machine with `HttpURLConnection`, app-private `.part`
  downloads, `PackageManager` archive/signer inspection, and a `FileProvider`
  handoff to the system installer. Failures log under `LatticeUpdater`.

## Scalability considerations

A 2.2 KiB Bloom summary requires roughly sixteen BLE frames at a 142-byte payload
budget. This is workable for a handshake, but large long-lived meshes should cap
summaries at approximately four layers and accept occasional retransmission, or
negotiate a more efficient reconciliation mechanism over a bulk transport.

The recorded simulator results also show that epidemic replication is expensive:
most nodes eventually store most bundles. Destination-aware forwarding is the main
architectural improvement for reducing storage and airtime as the network grows.

## Current architectural limits

- **Epidemic routing cost:** routing is epidemic rather than destination-aware.
  The recorded simulator baseline delivered 96.4% but left most nodes storing
  most bundles (average relay queue 1,564 bundles / 530 KiB), and every contact
  spends airtime on Bloom summaries and transfers. Destination-aware forwarding
  remains the primary planned optimization.
- **Group security and fan-out:** group chat does not provide MLS, sender keys,
  group forward secrecy, commit ordering, or cryptographic membership/revocation.
  Android groups are local fan-out lists: each message is sealed separately for
  every known member (O(members) envelopes, airtime, and relay storage), carries
  the full member list inside the payload, and derives delivery progress only
  from acknowledgements observed by the sender. There is no post-creation
  membership UI; group reactions stay local because device message IDs differ.
- **Identity and storage:** the database is encrypted at rest with SQLCipher; identity
  private seeds are wrapped by Android Keystore (StrongBox where available) and
  never touch the database. In the v2.4.1 source, new recovery codes
  are passphrase-encrypted v2 envelopes (legacy v1 raw codes still import), and
  restore/reset wipes database/sidecars, identity-scoped SharedPreferences and
  sidecars, app-private files/caches, and wrapped Keystore blobs/key, preserving
  only `lattice_profile/onboarded_v2` and refusing to rebuild if the wipe
  reports failure. There is no forward secrecy, key rotation protocol,
  revocation broadcast, or key transparency.
- **Profile freshness, transactions, and FFI:** signed monotonic profile
  revisions reject rollback, unsigned downgrade after a signed revision, and
  content substitution, but accepted revision state is local and there is no
  key-transparency log. Delivery, message, custody, receipt, and local-send
  batches are atomic within SQLite; cross-store updates and identity wipe/rebuild
  are not. FFI exports have panic boundaries, fail-closed poisoned-lock handling,
  and bounded inputs, but no sanitizer, fuzz, or independent ABI audit has been
  run.
- **BLE background reliability:** opportunistic BLE delivery depends on the
  foreground service and vendor/OS power policy; Doze, permission revocation, or
  process death pauses discovery/forwarding and there is no server wake-up or
  delivery guarantee. Rotating advertisement tokens and link-token dedupe are
  validated only by unit tests and emulator checks, not physical BLE radio tests.
- **Transports and payloads:** Wi-Fi bulk transfer is not implemented. Rich
  payloads are limited to photos resized to at most 1280 px whose compact
  thumbnail fits the encrypted payload, plus built-in GIF/emoji catalogs and
  coordinates; there is no arbitrary file transfer.
- **Simulator and platforms:** simulator radio and mobility are synthetic and do
  not establish handset battery or reliability guarantees; iOS transport and
  background restoration are not implemented.
- **Updates:** the manifest is fetched over HTTPS/GitHub without a detached
  signature and verification trusts the installed signing certificate; the
  published v2.4.0 release is debug-signed and there is no rollback/downgrade
  flow. Release Gradle tasks in the v2.4.1 source require external
  private keystore material and fail without it; no release keystore, release
  build, or certificate migration/publishing has been performed.

---

**Related:** [Project overview](../README.md) · [Security model](SECURITY.md) ·
[Testing and validation](TESTING.md)
