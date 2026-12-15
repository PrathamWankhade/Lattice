# Lattice — offline-first mesh messaging

**Lattice** is a private messaging app for places where the internet is unavailable
or unreliable. Nearby Android devices exchange messages over Bluetooth; sealed
store-and-forward bundles keep moving when a recipient is temporarily out of range.
End-to-end encrypted messages, signed presence beacons and QR safety numbers are
provided by the Rust core. This repository contains that core, the multi-node
simulator and the production Android shell.

Lattice is not an internet messenger with an offline toggle. Its interface makes
nearby links, delayed delivery and custody visible without turning every chat into
a network diagnostics console.

The design deliberately departs from the original spec in four places where the
spec contradicted itself or the platforms:

1. **No per-frame Ed25519 signature.** Relays mutate `ttl`/`hop_count`, so a
   signature over the routing header breaks at the first hop, and 64 bytes of
   signature on a ~142-byte BLE payload is untenable. Signatures live inside the
   sealed inner message, where only the recipient verifies them.
2. **Sealed sender, two layers.** The outer header is relay-visible and
   mutable; the inner envelope is opaque, signed and encrypted. Relays never
   learn the sender.
3. **Layered Bloom filter.** One 256-byte filter holds only ~214 IDs at 1% FP.
   The filter appends layers and never drops them, so there are no false
   negatives and the FP rate stays bounded.
4. **Age-based expiry alongside the hop budget.** A DTN bundle can sit for
   hours; hop count alone cannot expire it.

## Layout

```
crates/
  protocol/   outer frame codec, UUIDv7 IDs, fragmentation, layered Bloom, sync summary
  crypto/     Ed25519 + X25519 identity, sealed-sender envelope (ChaCha20-Poly1305)
  store/      BundleStore trait, in-memory backend, SQLCipher schema + repository
  dtn/        router, dedup, priority aging, per-link rate limit, eviction
  sim/        discrete-time multi-node simulator with delivery/latency metrics
android/      Kotlin/Compose app, BLE transport and foreground mesh service
showcase/     static UI preview and generated showcase image
```

## Android app and UI architecture

The Android app uses Jetpack Compose and Material 3 with a Lattice-specific dark
theme (`#080A0D` canvas, `#11151B` surfaces and `#00D5E8` primary actions). Its five
primary destinations are **Chats, People, Network, Groups and Settings**.

- **Chats first.** Conversation rows lead with identity, message preview, time and
  availability. RSSI, MTU, TTL, packet IDs and routing metadata no longer compete
  with the message list.
- **Plain-language delivery.** A confirmed acknowledgement is shown as
  **Delivered**. A direct message still awaiting its acknowledgement is **Sent ·
  awaiting receipt**; a stored bundle is **Waiting for connection**; an aged-out
  bundle is **Expired before delivery**. These are delivery states, not read
  receipts, and every state has an icon and text in addition to colour.
- **Progressive technical detail.** The thread includes date separators, verified
  identity, a compact privacy explanation and a familiar composer. Packet and
  custody information is available under the collapsed **Message details** card.
- **An explorable network.** The radar distinguishes connected, nearby and cached
  peers. Selecting a node opens a readable inspector with connection, identity,
  last-seen information and an explicit Message action; no raw MAC address is
  shown.
- **Accessible by default.** Primary actions use 44–48 dp touch targets, statuses
  do not rely on colour alone, and decorative radar/status motion follows
  Android's **Remove animations** setting.

The attachment button is intentionally honest in this build: it reports that media
attachments are not enabled rather than pretending to send a file. Emoji insertion
and text messaging work locally. See [`android/HOW_TO_RUN.md`](android/HOW_TO_RUN.md)
for native-library, SDK and device setup.

![Lattice Chats, conversation and Network screens](showcase/lattice_showcase.png)

## Quick start

```powershell
# default build: no OpenSSL, no SQLCipher, fast tests
cargo test --workspace

# routing simulation
cargo run -p mesh-sim -- --nodes 50 --rounds 600 --seed 42
cargo run -p mesh-sim -- --scenario chain --nodes 6 --rounds 400 --msg-rate 0.3
cargo run -p mesh-sim -- --offline-rate 0.02 --nodes 40 --rounds 800

# SQLCipher persistence tests (builds vendored OpenSSL; slow first time)
cargo test -p mesh-store --features sqlcipher
```

For the Android debug APK, build the Rust JNI library as described in the Android
guide, then run:

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

On Windows the vendored OpenSSL build needs a **native** Perl. Git's Cygwin Perl
is missing `Locale::Maketext::Simple`, so install Strawberry Perl:

```powershell
winget install -e --id StrawberryPerl.StrawberryPerl
$env:Path = "C:\Strawberry\perl\bin;C:\Strawberry\c\bin;$env:Path"
```

The build passes `no-asm`, so NASM is not required. First SQLCipher build takes
about 10 minutes because OpenSSL is compiled from source.

## Wire format

40-byte outer header, then an opaque payload:

```
| magic 0xB7 | version | type | flags | ttl | hop | payload_len (u16) |
| packet_id (16, UUIDv7) | dest_hint (8, BLAKE3) | created_at (u64) |
| payload ... |
```

Packet types: `0x01` presence, `0x02` Bloom sync, `0x03` direct, `0x04` group,
`0x05` receipt, `0x06` Wi-Fi handshake.

At a typical iOS MTU of 185 the frame budget is `185 - 3 - 40 = 142` payload
bytes. A 1 KB message is therefore ~8 fragments, not "MTU - 32".

## Sealed envelope

```
ciphertext = AEAD(
  signature(64) || version || sender_ed(32) || sender_x(32) ||
  recipient_x(32) || created_at(8) || content_type(1) || body_len(4) || body,
  aad = packet_id || dest_hint || packet_type
)
```

- Key: X25519(ephemeral, recipient static) → BLAKE3 derive-key.
- Signature scope includes `packet_id`, `dest_hint` and `packet_type`, so a
  relay cannot rebind the ciphertext to another routing header.
- Recipient is checked inside the ciphertext, so a valid envelope cannot be
  replayed to a different device.

## Persistence

`crates/store/schema.sql` is the production schema. `SqliteStore`:

- applies `PRAGMA key` before any read,
- sets `journal_mode=WAL`, `synchronous=NORMAL`, `foreign_keys=ON` on every
  connection (they are per-connection, not persistent),
- keeps `relay_bundles` under a byte cap by evicting low-priority, oldest
  bundles,
- prunes `seen_packets` on the same TTL as bundles.

The 256-bit key is expected to be wrapped by a non-exportable AES key in
Android Keystore / iOS Secure Enclave. **Neither platform can hold an Ed25519 or
X25519 key in hardware**: the Secure Enclave is P-256 only, and Android
Keystore/StrongBox exposes EC P-256, RSA, AES and HMAC. The hardware key wraps
the software seed; it does not own it.

## Router

The relay is epidemic (no destination awareness yet) with these controls:

- **Anti-entropy, not flooding.** Two nodes exchange a Bloom summary of held
  IDs and transfer only the difference. There is no broadcast storm and no
  per-packet flood lifetime.
- **Fresh-traffic quota.** 25% of each contact budget is reserved for the newest
  bundles, so a node with a large backlog cannot starve messages it just
  originated.
- **Per-link token bucket.** A sealed-sender relay cannot rate-limit by source
  identity, so airtime is capped per peer connection (240 frames/minute by
  default). Buckets are kept per `dest_hint` and pruned after an hour idle.
- **Priority aging.** One priority point per 10 minutes, capped at 255, so a
  low-priority bundle eventually outranks newer low-priority traffic.
- **Deterministic receipts.** A receipt ID is derived from the acked packet ID
  and the acking node's hint, so the same packet cannot generate duplicate
  receipts and simulation is reproducible.
- **Age and hop expiry.** A bundle expires after 24 hours or when `ttl` hits
  zero, whichever comes first.
- **Bloom false-positive probe.** A Bloom hit can be wrong, and because layers
  are never dropped the error would be permanent for that peer. Each contact
  re-sends one blocked bundle, rotating every 5 minutes, so no message can be
  hidden forever by a false positive.

`mesh-sim --seed N` is fully reproducible: packet IDs, contacts, mobility and
traffic all come from the seeded RNG.

## Simulator metrics

`mesh-sim` reports delivery ratio, latency percentiles, duplicate frames,
bytes/node/day and average store size. Baseline run (50 nodes, 600 rounds,
30 s/round, 150 m radius, 64 frames per contact):

| metric | value |
| --- | --- |
| delivery ratio | **96.4%** (809 / 839) |
| latency p50 / p95 / max | 150 s / 1,200 s / 2,880 s |
| duplicate frames | 0 |
| bytes per node per day | 2.6 MB |
| average relay queue | 1,564 bundles / 530 KiB |
| average Bloom layers | 8.6 (~2.2 KB summary) |

Two findings from the first runs:

1. **The per-contact budget dominated, and exposed a starvation bug.** With a
   naive oldest-first candidate window, delivery was only 34%: once a node held
   more than 512 bundles, newly generated messages were never in the candidate
   window. Reserving 25% of each contact budget for the newest bundles raised
   delivery to 96.4% at the *same* 64-frame cap. `--max-frames 256` also reached
   96.5%, but at four times the airtime.
2. **Epidemic replication is expensive.** Every node stores most messages
   (~1.5k bundles, 530 KiB) because there is no destination-aware forwarding
   yet. The next router iteration should gate forwarding on "has this peer seen
   the destination recently", which also keeps the 100 MB cap comfortable.

A 2.2 KB Bloom summary is ~16 BLE frames at a 142-byte payload budget. That is
workable for a handshake, but a production BLE path should cap the summary at
~4 layers and accept a few resends, or negotiate an IBLT over Wi-Fi for bulk
reconciliation.

The simulator uses the real codec, envelope, router and store. Only the radio
and contact schedule are synthetic.

## What is intentionally not here yet

- Destination-aware forwarding (the current router is epidemic).
- MLS groups. MLS assumes a Delivery Service that orders commits; a partitioned
  mesh has no such thing. Use sender-keys groups first, or add an explicit
  ordering layer.
- Wi-Fi Direct / Aware / Multipeer bulk transfer.
- Encrypted media attachments and media key wrapping. The Android composer makes
  this limitation explicit.
- An iOS transport and background-restoration shell.

## Next milestones

- Repeat the three-phone airplane-mode DTN test with ACKs and publish battery and
  delivery-latency measurements.
- Add destination-aware forwarding to reduce epidemic replication cost.
- Add a Wi-Fi bulk path and encrypted media attachments.
- Evolve the current mesh broadcast into sender-key groups with explicit
  membership semantics.
- Bring up iOS transport and measure its real background duty cycle.
