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
| `crates/store` | `BundleStore` abstraction, in-memory implementation, SQLCipher schema, and SQLite repository |
| `crates/dtn` | Epidemic routing, anti-entropy, deduplication, priority aging, per-link limits, custody, and eviction |
| `crates/sim` | Deterministic multi-node simulation and delivery/latency metrics |
| `crates/ffi` | Plain C ABI exposing the mesh node to foreign-language consumers |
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
unchanged. Stored bundles offered for forwarding are re-fragmented to a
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

The key schedule uses X25519 with an ephemeral sender key and the recipient's
static key, followed by BLAKE3 key derivation. Exact validation rules are
implemented in `crates/crypto` and exercised by the workspace tests.

## Persistence

`crates/store/schema.sql` defines the production schema. The SQLCipher-backed
`SqliteStore` implementation:

- applies `PRAGMA key` before any read;
- enables `journal_mode=WAL`, `synchronous=NORMAL`, and `foreign_keys=ON` for every
  connection because these pragmas are connection-scoped;
- keeps `relay_bundles` under a byte cap by evicting low-priority, older bundles;
- prunes `seen_packets` using the same retention horizon as bundles; and
- preserves recipient messages separately from transient relay custody where the
  schema requires it.

The 256-bit database key is intended to be wrapped by a non-exportable AES key in
Android Keystore or the corresponding platform facility. The hardware key wraps
software key material; Android Keystore/StrongBox does not directly store the
application's Ed25519 or X25519 identity keys.

On Android, the local profile (name, about line, avatar path, onboarding flag)
lives in `lattice_profile`; reactions live in `lattice_reactions`; groups and
per-group message logs live in `lattice_groups`; and chat photos are stored as
app-private JPEGs under `filesDir/lattice_media` with profile avatars under
`filesDir/profile`. These local records support the UI and are not part of the
relay protocol; inbound text and rich payloads still pass through the sealed
envelope and the SQLCipher message history.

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
| Compose UI | Onboarding, chats and rich chat, pin/clear/delete and message edit/delete actions, full-screen photos, contact/group info, groups, network, identity, settings, backup/restore, update controls, delivery states, and accessibility |
| Foreground service | Node lifecycle, permissions-aware startup, scan/advertise restart, wake handling, peer state, MTU-sized fragmentation, immediate receipt emission, message notifications, profile broadcast, and UI snapshots |
| BLE transport | Central and peripheral roles, GATT server/client, MTU negotiation, CCCD readiness, per-peer write serialization, and fragment reassembly at the FFI boundary |
| JNA bridge | Native-library loading, C function bindings, byte-buffer ownership, and conversion to Kotlin models |
| Rust mesh node | Identity, beacons, sealed messages, payload fragmentation/reassembly, bundle custody, receipts, synchronization, and routing |

The advertised primary packet carries the 128-bit Lattice service UUID. The scan
response uses a compact 12-byte service-data payload (`dest_hint[8] + nonce[4]`) to
remain within the legacy 31-byte advertising limit.

## Scalability considerations

A 2.2 KiB Bloom summary requires roughly sixteen BLE frames at a 142-byte payload
budget. This is workable for a handshake, but large long-lived meshes should cap
summaries at approximately four layers and accept occasional retransmission, or
negotiate a more efficient reconciliation mechanism over a bulk transport.

The recorded simulator results also show that epidemic replication is expensive:
most nodes eventually store most bundles. Destination-aware forwarding is the main
architectural improvement for reducing storage and airtime as the network grows.

## Current architectural limits

- Routing is epidemic rather than destination-aware.
- Group broadcast does not provide MLS-style membership and commit ordering.
  User-created groups on Android are local fan-out lists over direct messages,
  and group reactions stay local because device message IDs differ.
- Wi-Fi bulk transfer is not implemented. Rich payloads are limited to photos
  resized to at most 1280 px whose compact thumbnail fits the encrypted payload,
  plus built-in GIF/emoji catalogs and coordinates; there is no arbitrary file
  transfer.
- Simulator radio and mobility are synthetic and do not establish handset battery
  or reliability guarantees.
- iOS transport and background restoration are not implemented.

---

**Related:** [Project overview](../README.md) · [Security model](SECURITY.md) ·
[Testing and validation](TESTING.md)
