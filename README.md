<div align="center">

# Lattice

### Private messaging for disconnected environments.

**Nearby delivery over Bluetooth. Store-and-forward when contacts are out of range.<br>
End-to-end sealed messages, verifiable identities, and no internet dependency.**

[![Release v2.4.0](https://img.shields.io/badge/release-v2.4.0-FF7A24)](https://github.com/PrathamWankhade/Lattice/releases/tag/v2.4.0)
[![Rust 1.89+](https://img.shields.io/badge/Rust-1.89%2B-11151B?logo=rust&logoColor=white)](https://www.rust-lang.org/)
[![Android SDK 35](https://img.shields.io/badge/Android-SDK%2035-11151B?logo=android&logoColor=32D583)](android/HOW_TO_RUN.md)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-11151B?logo=jetpackcompose&logoColor=00D5E8)](android/HOW_TO_RUN.md)
[![Offline first](https://img.shields.io/badge/Network-Offline--first-11151B?logo=bluetooth&logoColor=8B7BFF)](docs/ARCHITECTURE.md)

<p align="center">
  <img src="docs/screenshots/chats-dark.png" alt="Lattice Chats inbox in the Obsidian dark theme" width="240">
  &nbsp;
  <img src="docs/screenshots/create-group.png" alt="Create group sheet in Lattice 2.2.1" width="240">
  &nbsp;
  <img src="docs/screenshots/profile.png" alt="Profile screen with a locally stored avatar photo" width="240">
</p>
<p align="center"><sub>Original physical-device screenshots from the Android validation runs.</sub></p>

</div>

## Overview

Lattice is an offline-first messaging system for places where connectivity is
unavailable, unreliable, or intentionally switched off. Android devices discover
nearby peers over Bluetooth Low Energy, exchange end-to-end sealed messages, and
carry encrypted bundles until a later contact makes delivery possible.

The repository combines a **Rust protocol and routing core**, a **reproducible
multi-node simulator**, and a **Kotlin/Jetpack Compose Android application**.
Lattice is not an internet messenger with an offline toggle: nearby links, delayed
delivery, and message custody are fundamental parts of the product experience.

## What's new in 2.4.0

Lattice 2.4.0 is the **Security & Reliability Release**. It addresses the P0
findings from the security red-flags review:

- **Database encryption at rest** — bundled SQLCipher (LibTomCrypt provider via
  a vendored `libsqlite3-sys` patch, no OpenSSL or system SQLite) encrypts the
  entire app-private database, including WAL and journal siblings. The random
  256-bit database key is passed as a raw key, never stored in the database,
  and wrapped by an Android Keystore AES-GCM key (StrongBox where available on
  API 28+, TEE fallback otherwise). Opening an unkeyed file or using the wrong
  key fails. A legacy plaintext database is migrated on first open into a new
  encrypted file, verified with `PRAGMA integrity_check`, and its plaintext file
  and WAL/SHM/journal siblings are deleted.
- **Protected identity private keys** — Ed25519/X25519 seeds are wrapped by
  Android Keystore and never stored in the database. Fresh installs generate
  and wrap seeds before the database is opened; a migrating database exports
  its legacy seeds once so Android can wrap them before the legacy columns are
  cleared. If an identity row exists without protected seeds, the service fails
  closed instead of minting a replacement identity. Reset/restore clears the
  wrapped blobs and deletes the Keystore wrapping-key alias.
- **Plaintext log removal** — message bodies and secret material are no longer
  written to Android logs or Rust output; remaining lines carry only IDs,
  sender keys, lengths, and counts.
- **Packet-ID deduplication hardening** — destinations commit `seen_packets`
  only after a packet authenticates, so malformed, unauthenticated, or expired
  frames no longer poison deduplication or suppress a later valid packet.
  Relays use a bounded, temporary in-memory seen-ID cache (4,096 entries,
  3,600-second TTL, expiry checked first) that is never persisted, and per-peer
  BLE outbound queues are bounded as a first pass.
- **Honest limits remain documented** — there is still no forward secrecy or
  session ratchet, no MLS-style group keys/membership, no independent
  cryptographic review, and no anti-abuse protocol beyond bounded storage,
  bounded relay seen state, and expiry. See [Security model](docs/SECURITY.md)
  and [Feature status](docs/FEATURE_STATUS.md).

## What's new in 2.4.1 (source; not yet published)

The source declares **2.4.1** (`versionCode 9`). The v2.4.1 release has not been
published; the latest published release remains v2.4.0, and its assets are
untouched. The v2.4.1 source adds:

- **Transactional delivery and receipts** — durable delivery, message insert,
  status/seen-ID, custody, transmission log, receipt confirmation, and
  local-send updates commit in one SQLite transaction and roll back together on
  failure.
- **BLE identity privacy** — advertisements carry a rotating 12-byte token per
  five-minute epoch instead of the stable destination hint; duplicate links are
  reconciled by authenticated presence identity, and scans never create
  placeholder peers.
- **Passphrase-encrypted recovery codes and complete wipe** — new backups use
  `lattice-key:v2:pbkdf2-sha256-aes-256-gcm:...` (PBKDF2-HMAC-SHA256 with
  120,000 default iterations, 10,000–300,000 accepted, plus AES-256-GCM) while
  legacy `lattice-key:v1:` codes remain importable. Restore and reset wipe the
  database, identity-scoped preferences, sidecars, app-private files/caches,
  and Keystore blobs/key, preserving only `lattice_profile/onboarded_v2` and
  refusing to rebuild if the wipe fails.
- **Signed profile revisions** — Rust signs and verifies canonical
  `mesh/profile/v1` bytes with a monotonic revision; accepted peers reject bad
  signatures, rollback, unsigned downgrade after a signed revision, and content
  substitution.
- **Reassembly and FFI hardening** — bounded per-peer/global reassembly quotas,
  metadata caps, and link-peer origin binding; panic boundaries, fail-closed
  poisoned-lock handling, bounded FFI inputs, and overflow-safe output helpers
  across the exports.
- **External release signing gate** — release Gradle tasks require private
  keystore material via `lattice.release.*` properties or `LATTICE_RELEASE_*`
  environment variables and fail without it; there is no debug fallback. No
  release keystore, certificate rotation, release build, or publishing has been
  performed.

These changes have **not** had an independent cryptographic, protocol, FFI, or
Android security review. Physical BLE/background validation was not re-run;
emulator-only validation is recorded in [Testing and validation](docs/TESTING.md).

## What's new in 2.3.0

- **Identity recovery codes (v1; superseded by v2 in the v2.4.1 source)** — Settings → Identity & keys now has **Restore keys** beside
  **Backup keys**. Backup copies
  `lattice-key:v1:<ed25519-seed>:<x25519-seed>` (64 hex characters per seed) to
  the clipboard; Restore validates it, tears the node down, wipes the local
  database and queued bundles, then reopens the node with the restored seeds
  through the new `onebit_mesh_node_open_with_seeds` FFI call. The code is raw
  private key material, so anyone who reads it can impersonate the identity;
  contacts must re-verify the restored key.
- **Hardened in-app updates** — startup update checks now target the published
  GitHub `releases/latest/download/update.json` manifest by default. The updater
  requires HTTPS (except loopback/emulator test hosts), re-checks redirects,
  caps the manifest at 64 KiB and the APK at 200 MiB, requires SHA-256 and
  `sizeBytes`, enforces the size while streaming, and verifies package name,
  version code, SHA-256, and signing certificate before opening the system
  installer. Rejected packages are deleted and failures are logged under
  `LatticeUpdater`.
- **Group and profile fixes carried forward** — group-creation announcements,
  member-side group threads, shared profile photos, and refresh indicators from
  v2.2.0/v2.2.1 are included; see the notes below.

## What's new in 2.2.1

- **Groups appear on members the moment they are created** — creating a group
  now sends a sealed `groupcreate` control envelope to every selected member
  (queued store-and-forward when they are out of range). Member devices add the
  group to their Groups tab right away, before any message is sent, without
  adding anything to the personal chat thread. Older builds still recreate the
  group on the first group message.

## What's new in 2.2.0

- **Real group chats** — a group message now travels as a sealed group envelope
  carrying the group id, name and full member list. Members recreate the group
  on their device and see the message inside the group thread, not as a private
  chat from the sender. Groups created by the admin now appear on every member's
  device automatically.
- **Group sender identity** — incoming group messages show the sender's profile
  name, and member counts are consistent on the admin and member sides.
- **Shared profile photos** — saving your profile also shares a compact avatar
  with peers over the sealed channel, so your photo appears in their contact
  info and chat headers, not just on your device.
- **Refresh affordances** — the Chats header and the Network scan button show a
  clear refreshing indicator while they re-scan for peers.

## What's new in 2.1.1

- Incoming-message notifications are suppressed only while Lattice is actually
  resumed in the matching conversation, so background alerts are not lost after
  visiting a thread.
- QR scan-and-chat now remembers a scanned peer even before its signed beacon
  arrives, then opens the direct thread automatically.

## What's new in 2.1.0

Lattice 2.1.0 makes everyday conversation controls feel closer to a mainstream
messenger while preserving the offline, sealed-sender protocol:

- **Chat and group management** — long-press a conversation to view contact or
  group info, pin it, clear its history, or delete it. Pinned chats stay at the
  top and deleted conversations return when newer activity arrives.
- **Message actions** — long-press a bubble for reactions, copy, edit, and
  delete. Edits and deletes travel as sealed control envelopes, so both devices
  reconstruct the same conversation after restart.
- **Faster delivery ticks** — the recipient returns its cryptographic receipt on
  the same BLE link instead of waiting for the next periodic sync, so double
  ticks appear immediately after delivery.
- **Incoming message notifications** — a high-priority message channel with a
  theme-matched dark/light mark, sender preview, and a deep link into the exact
  conversation. Control envelopes stay quiet.
- **Profile propagation** — saving a name or about line immediately updates the
  signed presence beacon and sends a profile envelope to known peers, so their
  contact sheet shows your new name without scanning QR again.
- **Full-screen photos** — tap a shared image to open an immersive viewer with
  pinch zoom, pan, and double-tap zoom.
- **QR scan-and-chat** — scanning a peer QR can verify the safety number and
  open that direct thread once the signed presence beacon provides its keys.
- **User-selected backup** — export profile, avatar, chat photos, groups,
  reactions, pins, and message history to a JSON file. Android auto-backup and
  device-to-device transfer are disabled; uninstall removes local data.

## What's new in 2.0.0

Lattice 2.0.0 is the first release that feels like a complete messenger while
staying fully offline:

- **First-run onboarding** introduces what Lattice is and how nearby delivery
  works, then creates a local identity with a display name, about line, profile
  photo, and a stable Lattice user ID derived from the device key.
- **WhatsApp-style conversation details** — tapping the header opens contact or
  group info with avatar, about line, Lattice ID, safety number, shared media
  counts, and verification actions.
- **Rich chat** — camera and gallery photos, animated GIF stickers, an offline
  emoji keyboard with enlarged emoji-only messages, current location and live
  location sharing, and long-press emoji reactions that travel across devices.
- **Smoother, calmer motion** — retuned elastic press feedback, gated radar
  animation, a fixed empty Network state, and theme-aware true-black /
  true-white surfaces across Android 7.0 through Android 15.
- **MTU-aware message fragmentation** — sealed payloads larger than one BLE
  frame are fragmented and reassembled end-to-end, including through
  store-and-forward relays, so photos and rich payloads deliver reliably.

## Documentation

| Guide | What it covers |
| --- | --- |
| [Android setup and installation](android/HOW_TO_RUN.md) | Prerequisites, native builds, Android Studio, installation, and troubleshooting |
| [System architecture](docs/ARCHITECTURE.md) | Modules, message flow, wire format, sealed envelopes, persistence, and routing |
| [Security model](docs/SECURITY.md) | Cryptographic protections, identity verification, metadata boundaries, and limitations |
| [Feature status](docs/FEATURE_STATUS.md) | Implemented hardening, remaining P1/P2 gaps, and validation scope for v2.4.1 and the historical v2.4.0 baseline |
| [Testing and validation](docs/TESTING.md) | Rust tests, simulator scenarios, recorded metrics, and physical-device checklists |
| [Obsidian Grid design system](docs/DESIGN.md) | Visual principles, color tokens, geometric icons, screen rules, and accessibility |

## Why Lattice

| Capability | Implementation |
| --- | --- |
| **Nearby messaging** | Dual-role Android BLE transport with GATT connections, MTU negotiation, and fragmentation |
| **Delayed delivery** | Store-and-forward DTN bundles with custody, expiry, acknowledgements, and anti-entropy sync |
| **Private content** | X25519 key agreement, ChaCha20-Poly1305 authenticated encryption, and Ed25519 signatures |
| **Verifiable identity** | Persistent device identity, trust-on-first-use state, QR verification, and safety numbers |
| **Local profile** | Onboarding name, about line, photo, and a stable `LT-XXXX-XXXX-XXXX` Lattice ID derived from the device key |
| **Rich conversations** | Photos, animated GIF stickers, offline emojis with jumbo sizing, location and live location, and reactions |
| **Sender confidentiality** | Sender identity and signature are carried inside the sealed inner envelope |
| **Understandable delivery** | Distinct sent, waiting, delivered, and expired states rather than ambiguous offline behavior |
| **Conversation controls** | Pin, clear, delete, edit, delete-message, copy, and full-screen photo actions |
| **Local backup** | User-selected JSON export/import for profile, media, groups, reactions and history (identity keys are not included) |
| **Identity recovery** | Offline passphrase-encrypted `lattice-key:v2:` code (PBKDF2-HMAC-SHA256 + AES-256-GCM) with legacy `v1` import, full identity-change wipe, and preserved onboarding flag (v2.4.1 source) |
| **Validated updates** | In-app manifest check, bounded download, SHA-256 and package/version/signing-certificate verification before installer handoff |
| **Reproducible evaluation** | Seeded multi-node simulation using the real codec, envelope, router, and store |

## How it works

1. **Discover.** Devices advertise and scan for nearby Lattice peers over BLE.
2. **Authenticate.** Presence beacons establish peer identity; QR verification can
   upgrade a contact from TOFU to verified.
3. **Seal.** The sender signs and encrypts the inner message for the intended
   recipient. Relays handle only the outer routing header and ciphertext.
4. **Carry and deliver.** A direct link delivers immediately when possible. If the
   recipient is absent, nearby devices hold and forward the bundle until a later
   encounter, expiry, or hop-limit exhaustion.

```text
┌──────────────────────────── Android application ────────────────────────────┐
│                                                                            │
│  Compose UI  →  Foreground mesh service  →  BLE central + peripheral       │
│                     │                                                      │
│                     └── JNA / C ABI                                        │
│                            │                                               │
└────────────────────────────┼───────────────────────────────────────────────┘
                             ▼
┌──────────────────────────────── Rust core ──────────────────────────────────┐
│  Protocol  →  Crypto  →  DTN router  →  Bundle store                       │
│                                                                            │
│  Codec and fragmentation   Sealed envelope   Sync, custody, expiry         │
└────────────────────────────────────────────────────────────────────────────┘
```

See [System architecture](docs/ARCHITECTURE.md) for the complete data flow and
protocol details.

## Repository layout

```text
Lattice/
├── crates/
│   ├── protocol/       Frame codec, UUIDv7 IDs, fragmentation, layered Bloom sync
│   ├── crypto/         Ed25519/X25519 identity and sealed-sender envelopes
│   ├── store/          BundleStore abstraction, memory backend, SQLCipher store
│   ├── dtn/            Routing, deduplication, custody, priority, and eviction
│   ├── sim/            Deterministic multi-node network simulator
│   └── ffi/            Plain C ABI used by the Android shell
├── android/            Kotlin app, Compose UI, BLE transport, foreground service
├── showcase/           Static product UI showcase (HTML source and fonts)
└── docs/               Architecture, security, validation guides, and screenshots
```

## Quick start

### Prerequisites

- **Rust 1.89 or newer**, installed through `rustup`
- For Android: **JDK 17**, Android SDK Platform 35, an Android NDK, and `cargo-ndk`

### Build and test the Rust workspace

```powershell
# Workspace tests use bundled SQLCipher + LibTomCrypt; no OpenSSL is required.
cargo test --workspace

# Formatting check.
cargo fmt --all -- --check

# Reproducible routing simulation.
cargo run -p mesh-sim -- --nodes 50 --rounds 600 --seed 42
```

`cargo clippy --workspace --all-targets -- -D warnings` is configured as a lint
command, but the current workspace still has pre-existing baseline Clippy
warnings (for example `type_complexity`, derivable impls, and FFI
`not_unsafe_ptr_arg_deref` lints), so it is not a clean gate for this release.

### Build the Android application

Build the Rust JNI library before opening or assembling the Android project. From
the repository root:

```powershell
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk

cargo ndk --platform 24 -t arm64-v8a -t armeabi-v7a -t x86_64 `
  -o android/app/src/main/jniLibs `
  build --release -p mesh-ffi

Set-Location android
.\gradlew.bat :app:assembleDebug
```

The first Rust build compiles bundled SQLCipher and LibTomCrypt through the
vendored `libsqlite3-sys` patch and the `sqlcipher-src` crate (no OpenSSL or
system SQLite); dependencies are fetched by Cargo as usual on the first build.

The debug APK is written to:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

For NDK selection, Android Studio setup, device permissions, installation, and
troubleshooting, follow the [Android guide](android/HOW_TO_RUN.md).

## Releases and in-app updates

v2.4.0 publishes two assets on the GitHub release:

- `Lattice-v2.4.0-debug.apk` — the debug-signed APK (`versionCode 8`,
  `versionName "2.4.0"`, 36,092,601 bytes).
- `update.json` — the manifest read by the in-app updater.

Builds from v2.3.0 onward default to
`https://github.com/PrathamWankhade/Lattice/releases/latest/download/update.json`.
Override it for a local test build with the Gradle property
`-Plattice.updateManifestUrl=http://10.0.2.2:8765/update.json` or the
`LATTICE_UPDATE_MANIFEST_URL` environment variable; setting it empty disables
automatic startup checks while keeping the manual Check button informative.
**Automatic updates** on the About page (default on) controls the launch check
and automatic download; turning it off skips background checks while manual
Check remains available.

```json
{
  "versionCode": 8,
  "versionName": "2.4.0",
  "apkUrl": "https://github.com/PrathamWankhade/Lattice/releases/download/v2.4.0/Lattice-v2.4.0-debug.apk",
  "sha256": "943a2418d363ffd286a3ffb1fb8c346e455da4f2d3025cd6d73b7fbaa3193602",
  "sizeBytes": 36092601,
  "notes": "optional release notes"
}
```

The updater accepts HTTPS URLs (cleartext HTTP only for `localhost`,
`127.0.0.1`, and the emulator host alias `10.0.2.2`), validates every redirect,
caps the manifest at 64 KiB and the APK at 200 MiB, requires `sha256` and
`sizeBytes`, enforces the byte count while downloading, checks the SHA-256, and
verifies that the downloaded package has the expected package name and version
and is signed by the same certificate set as the installed app before opening
the system installer. Rejected packages are deleted. The manifest itself is
protected by HTTPS/GitHub rather than a separate signature; the signing
certificate check is what prevents an attacker-controlled manifest from
installing a foreign-signed APK.

The v2.4.0 APK is signed with the standard Android debug keystore (signing
certificate SHA-256
`0f4705b28754bce34fca8fb0288221eead871cbff9348cb35279b10eadd2064b`).

**Upgrading:** v2.3.0 and later builds already check the default manifest and can
update in-app to v2.4.0 (same signing key, higher `versionCode`). v2.2.1 and
earlier builds had no default update manifest URL and cannot discover v2.4.0
in-app; install `Lattice-v2.4.0-debug.apk` manually once (or `adb install -r
...`). Installs signed by the same key keep existing data and migrate the legacy
database on first launch; a signing-key mismatch requires uninstall and loses
app-private data unless backed up. Future releases delivered in-app to existing
debug-signed installs must keep that signing certificate and attach a matching
`update.json`; a certificate change needs a planned manual migration. Release
Gradle tasks in the v2.4.1 source require external private keystore
material via `lattice.release.*` Gradle properties or `LATTICE_RELEASE_*`
environment variables and fail if it is missing; there is no debug-signing
fallback. No release keystore, certificate rotation, release build, or
publishing has been performed.

## Android experience

The interface uses the **Obsidian Grid** design system: a true-black foundation,
geometric outline icons, and a restrained orange-yellow gradient for identity and
key actions. It makes an unusual transport feel familiar without hiding the
consequences of disconnected delivery. See [the design guide](docs/DESIGN.md) for
screen rules and implementation tokens.

- **Four primary destinations** — Chats, People, Network, and Groups — with
  Settings reached from the Chats gear and a four-tab bottom bar.
- **First-run onboarding** introduces the app and how nearby delivery works, then
  creates a local profile (display name, about line, avatar, and Lattice ID).
- **Real navigation** with a back stack, predictive back, and swipe-back; the
  Network tab is a calm topology view with a clean empty state when no peers are
  nearby.
- **Conversation-first hierarchy** prioritizes identity, message previews, time,
  and availability instead of packet telemetry.
- **Progressive detail** keeps packet IDs, TTL, MTU, custody, and routing metadata
  inside Message details and the Network screen.
- **Accessible status communication** pairs color with icons and text, uses
  44–48 dp primary touch targets, follows the system Light/Dark appearance, and
  respects Android's Remove animations setting.

### Screens

All images below are original captures from the physical Android devices used in
the validation runs (see [Testing and validation](docs/TESTING.md)).

| Onboarding | Chats | Groups |
| --- | --- | --- |
| <img src="docs/screenshots/onboarding.png" alt="Onboarding page explaining how Lattice works" width="240"><br><sub>How nearby delivery and store-and-forward work</sub> | <img src="docs/screenshots/chats-dark.png" alt="Chats inbox in the Obsidian dark theme" width="240"><br><sub>Chats in Obsidian (dark)</sub> | <img src="docs/screenshots/groups-dark.png" alt="Groups tab with per-group chats" width="240"><br><sub>Groups with per-group threads and delivery bars</sub> |
| **Create group** | **Group conversation** | **Rich composer** |
| <img src="docs/screenshots/create-group.png" alt="Create group bottom sheet" width="240"><br><sub>Create a group and pick nearby members (v2.2.1)</sub> | <img src="docs/screenshots/group-thread.png" alt="Group conversation thread" width="240"><br><sub>Messages stay inside the group thread</sub> | <img src="docs/screenshots/rich-composer.png" alt="Expanded attachment composer" width="240"><br><sub>Camera, Gallery, GIF, Location, Live</sub> |
| **Contact info** | **Network (Daybreak)** | **Settings** |
| <img src="docs/screenshots/contact-info.png" alt="Contact info screen with safety number and Lattice ID" width="240"><br><sub>Avatar, Lattice ID, safety number, counts</sub> | <img src="docs/screenshots/network-light.png" alt="Network screen empty state in the Daybreak light theme" width="240"><br><sub>Clean empty state with Scan again refresh</sub> | <img src="docs/screenshots/settings-dark.png" alt="Settings screen in the Obsidian dark theme" width="240"><br><sub>Profile, Appearance, Security, Routing &amp; Power</sub> |

### Rich conversations

Chats carry the features people expect from a modern messenger without ever
needing a server:

- **Photos** from the camera or gallery are resized to at most 1280 px, stored
  app-privately on the sender, and sent as a compact thumbnail plus media ID so
  the receiver renders immediately.
- **GIF stickers** come from a built-in animated Compose catalog that is fully
  offline.
- **Emoji** come from an offline categorized keyboard; messages made only of a
  few emoji render enlarged, WhatsApp-style.
- **Location** can be shared once or as a live location for 15 minutes with
  periodic updates and a countdown.
- **Reactions** on any message (long-press) include the usual emoji set and sync
  to the other device as encrypted control envelopes.

### Delivery language

| UI state | Meaning |
| --- | --- |
| **Sent · awaiting receipt** | A direct message was sent, but its acknowledgement has not arrived |
| **Waiting for connection** | The bundle is stored locally and can travel after a later contact |
| **Delivered** | Lattice received the recipient's delivery acknowledgement |
| **Expired before delivery** | The bundle reached its age or hop limit before acknowledgement |

Delivery states describe transport, **not whether a person has read a message**.
Rich payloads use a `LATTICE2:` JSON envelope inside the same sealed message;
unknown payload types degrade to plain text, and unframed legacy messages remain
plain text. Photos are capped at 1280 px and the compact thumbnail travels inside
the encrypted payload; there is no cloud upload of any kind. The app targets
Android 7.0 (API 24) through Android 15 (API 35) and adapts to old and new
runtime-permission models.

## Security at a glance

Lattice protects message contents with an opaque, signed, encrypted inner envelope
while exposing only the mutable outer header required for relay routing. QR safety
numbers help users detect identity substitution. Message history, peers, and
relay state are stored in a SQLCipher-encrypted database at rest; its random
256-bit key and the Ed25519/X25519 identity seeds are wrapped by an Android
Keystore AES-GCM key (StrongBox where available, TEE fallback otherwise). A
legacy plaintext database is migrated on first open. In the v2.4.1 source, new
recovery codes are passphrase-encrypted (legacy v1 codes still
import), profile updates carry signed monotonic revisions with rollback
protection, BLE advertisements rotate a short-lived token, and delivery,
receipt, and local-send store updates are transactional. There is no forward
secrecy, group key ratchet, or cryptographic revocation protocol yet, and the
storage/crypto and v2.4.1 hardening paths have not had an independent
security review.

Lattice does **not** claim to be “unhackable.” Relay-visible metadata, physical
device compromise, malicious recipients, group-member visibility, clipboard
leakage of recovery codes, operating-system background limits, and denial of
service remain relevant risks. Read the [Security model](docs/SECURITY.md) before
using the project in a high-risk environment.

## Simulation snapshot

The simulator uses the real protocol, crypto, router, and store; only radio
propagation and contact schedules are synthetic. A recorded 50-node, 600-round
baseline produced:

| Metric | Recorded value |
| --- | ---: |
| Delivery ratio | **96.4%** (809 / 839) |
| Latency p50 / p95 / max | 150 s / 1,200 s / 2,880 s |
| Duplicate frames | 0 |
| Traffic per node per day | 2.6 MB |
| Average relay queue | 1,564 bundles / 530 KiB |
| Average Bloom layers | 8.6 (~2.2 KB summary) |

These figures are a reproducible engineering baseline, not a guarantee of
real-world radio or battery performance. Commands, scenarios, interpretation, and
physical-device checklists are in [Testing and validation](docs/TESTING.md).

## Project status

### Implemented

- Rust protocol, crypto, persistence, routing, FFI, and simulator crates
- Android dual-role BLE transport and foreground mesh service
- Direct messages, acknowledgements, store-and-forward relay, and identity persistence
- MTU-aware fragmentation and reassembly for rich payloads, including store-and-forward
- QR verification and safety-number workflows
- First-run onboarding, local profile, contact info, and group info
- Rich chat: photos, GIF stickers, emoji and jumbo emoji, location and live
  location, and cross-device reactions
- Multiple local groups with per-group chats, a New Message sheet, and Network,
  Settings, About, and update surfaces
- Group creation announcements and member-side group threads over direct sealed
  fan-out envelopes, plus shared profile/avatar propagation and refresh controls
- Offline identity recovery codes with destructive restore, and a hardened
  GitHub-backed in-app update path with package/signature verification
- SQLCipher-encrypted at-rest persistence with Android Keystore-wrapped
  database key and identity seeds, including legacy plaintext migration
  (no independent cryptographic review yet)
- Authentication-gated destination packet-ID dedup, bounded non-persistent
  relay seen cache, and bounded per-peer BLE outbound queues (first pass)
- v2.4.1 source hardening (not in published v2.4.0): passphrase-encrypted
  v2 recovery codes with legacy v1 import and complete identity-change wipe;
  transactional delivery/receipt storage; rotating BLE advertisement tokens;
  signed profile revisions with rollback protection; bounded reassembly quotas
  and link-origin binding; FFI panic/lock/input hardening; external release-signing
  gate with no debug fallback (no release build or certificate migration done)

### Planned

- Destination-aware forwarding to reduce epidemic replication cost
- Wi-Fi bulk transport and larger file attachments
- Sender-key or MLS-style groups with cryptographic membership, ordering, and
  forward secrecy
- Identity-key rotation/revocation and forward-secret session ratchets
- Relay quotas/rate limits, capability negotiation, and adversarial/fuzz testing
  across protocol and FFI boundaries
- Expanded physical-device BLE reliability matrix, selective storage-cleanup UI,
  error taxonomy, accessibility validation, and an independent security review
- Additional long-duration device, battery, and delivery-latency measurements
- iOS transport and background restoration

## Development workflow

1. Create a focused branch from `main`.
2. Keep transport behavior changes separate from presentation-only changes where
   practical.
3. Run `cargo fmt`, `cargo clippy`, and `cargo test --workspace` for core changes.
4. Run `.\gradlew.bat :app:assembleDebug` from `android/` for Android changes.
5. Validate physical-device behavior for BLE, identity, or DTN changes; simulator
   success alone does not validate Android radio behavior.
6. Update the relevant guide whenever setup, security, protocol, or user-facing
   behavior changes.

---

<div align="center">

**Lattice — when the network disappears, the conversation doesn't.**

</div>
