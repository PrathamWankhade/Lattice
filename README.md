<div align="center">

# Lattice

### Private messaging for disconnected environments

**Nearby delivery over Bluetooth. Store-and-forward when contacts are out of range.<br>
Sealed messages, verifiable identities, and no internet dependency.**

[![Latest release](https://img.shields.io/badge/release-v2.4.0-FF7A24)](https://github.com/PrathamWankhade/Lattice/releases/tag/v2.4.0)
[![Source](https://img.shields.io/badge/source-v2.4.1-8B7BFF)](android/app/build.gradle)
[![Android](https://img.shields.io/badge/Android-7.0%20%E2%80%93%2015-3DDC84?logo=android&logoColor=white)](android/HOW_TO_RUN.md)
[![Rust](https://img.shields.io/badge/Rust-1.89%2B-F74C00?logo=rust&logoColor=white)](https://www.rust-lang.org/)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?logo=jetpackcompose&logoColor=white)](docs/DESIGN.md)
[![Offline first](https://img.shields.io/badge/Network-offline--first-11151B?logo=bluetooth&logoColor=white)](docs/ARCHITECTURE.md)

<p align="center">
  <img src="docs/screenshots/chats-dark.png" alt="Lattice Chats inbox in the Obsidian dark theme" width="240">
  &nbsp;
  <img src="docs/screenshots/create-group.png" alt="Create group sheet in Lattice" width="240">
  &nbsp;
  <img src="docs/screenshots/profile.png" alt="Lattice profile screen with a locally stored avatar photo" width="240">
</p>
<p align="center"><sub>Original physical-device screenshots from the Android validation runs.</sub></p>

</div>

---

## Overview

Lattice is an offline-first messenger for places where connectivity is unavailable,
unreliable, or intentionally switched off. Android devices discover nearby peers
over Bluetooth Low Energy, exchange sealed messages, and carry encrypted bundles
until a later contact makes delivery possible.

Lattice is not an internet messenger with an offline toggle. Nearby links, delayed
delivery, message custody, and identity verification are fundamental parts of the
product experience.

- **No servers.** Messages travel directly between devices or through nearby relays.
- **No accounts.** Identity is created locally on the device.
- **No internet dependency.** Discovery, messaging, and delivery work without connectivity.
- **Verifiable identities.** QR safety numbers help users detect identity substitution.

## Highlights

| | |
| --- | --- |
| **Nearby delivery** | Dual-role BLE transport with GATT connections, MTU negotiation, and fragmentation |
| **Delayed delivery** | Store-and-forward bundles with custody, expiry, acknowledgements, and anti-entropy sync |
| **Private content** | Sealed, signed, encrypted messages; relays see only routing metadata |
| **Local profile** | Name, about line, photo, and a stable `LT-XXXX-XXXX-XXXX` Lattice ID |
| **Rich conversations** | Photos, GIF stickers, offline emoji, location, live location, and reactions |
| **Groups** | Local group threads with sealed fan-out to members |
| **Identity recovery** | Passphrase-encrypted recovery codes with legacy import and complete identity wipe |
| **Verified updates** | Bounded in-app updates with package, version, digest, and signer checks |

## How it works

1. **Discover.** Devices advertise and scan for nearby Lattice peers over BLE.
2. **Authenticate.** Signed presence beacons establish peer identity; QR verification can upgrade a contact from trust-on-first-use to verified.
3. **Seal.** The sender signs and encrypts the inner message for the intended recipient. Relays handle only the outer routing header and ciphertext.
4. **Carry and deliver.** A direct link delivers immediately when possible. If the recipient is absent, nearby devices hold and forward the bundle until a later encounter, expiry, or hop-limit exhaustion.

```text
┌──────────────────────────── Android application ────────────────────────────┐
│  Compose UI  →  Foreground mesh service  →  BLE central + peripheral       │
│                     │                                                      │
│                     └── JNA / C ABI                                        │
└────────────────────────────┼───────────────────────────────────────────────┘
                             ▼
┌──────────────────────────────── Rust core ──────────────────────────────────┐
│  Protocol  →  Crypto  →  DTN router  →  Bundle store                       │
└────────────────────────────────────────────────────────────────────────────┘
```

See [System architecture](docs/ARCHITECTURE.md) for the complete data flow and
protocol details.

## Screens

| Onboarding | Chats | Groups |
| --- | --- | --- |
| <img src="docs/screenshots/onboarding.png" alt="Onboarding page explaining how Lattice works" width="240"><br><sub>How nearby delivery and store-and-forward work</sub> | <img src="docs/screenshots/chats-dark.png" alt="Chats inbox in the Obsidian dark theme" width="240"><br><sub>Chats in Obsidian (dark)</sub> | <img src="docs/screenshots/groups-dark.png" alt="Groups tab with per-group chats" width="240"><br><sub>Groups with per-group threads and delivery bars</sub> |

| Create group | Group conversation | Rich composer |
| --- | --- | --- |
| <img src="docs/screenshots/create-group.png" alt="Create group bottom sheet" width="240"><br><sub>Create a group and pick nearby members</sub> | <img src="docs/screenshots/group-thread.png" alt="Group conversation thread" width="240"><br><sub>Messages stay inside the group thread</sub> | <img src="docs/screenshots/rich-composer.png" alt="Expanded attachment composer" width="240"><br><sub>Camera, Gallery, GIF, Location, Live</sub> |

| Contact info | Network | Settings |
| --- | --- | --- |
| <img src="docs/screenshots/contact-info.png" alt="Contact info screen with safety number and Lattice ID" width="240"><br><sub>Avatar, Lattice ID, safety number, counts</sub> | <img src="docs/screenshots/network-light.png" alt="Network screen empty state in the Daybreak light theme" width="240"><br><sub>Clean empty state with Scan again refresh</sub> | <img src="docs/screenshots/settings-dark.png" alt="Settings screen in the Obsidian dark theme" width="240"><br><sub>Profile, Appearance, Security, Routing &amp; Power</sub> |

## Conversation features

- **Photos** from the camera or gallery are resized, stored app-privately, and sent as a compact thumbnail plus media ID so the receiver renders immediately.
- **GIF stickers** come from a built-in animated catalog that is fully offline.
- **Emoji** come from an offline categorized keyboard; messages made only of a few emoji render enlarged.
- **Location** can be shared once or as a live location for 15 minutes with periodic updates and a countdown.
- **Reactions** on any message include the usual emoji set and sync to the other device as encrypted control envelopes.
- **Delivery states** distinguish sent, waiting, delivered, and expired rather than showing ambiguous offline behavior.

Delivery states describe transport, **not whether a person has read a message**.

## Getting started

### Install

The latest published release is **v2.4.0**. The current source declares **v2.4.1**
(`versionCode 9`), but no v2.4.1 release has been published yet. Download the
published APK from the [GitHub releases page](https://github.com/PrathamWankhade/Lattice/releases/tag/v2.4.0)
and install it on an Android device with Bluetooth LE.

> The published v2.4.0 APK is a debug-signed development build. Treat it as such,
> and read the [Security model](docs/SECURITY.md) before using Lattice in a
> high-risk environment.

### Build from source

Lattice combines a Rust protocol core with a Kotlin/Jetpack Compose Android app.
For a complete setup guide, follow [Android setup and installation](android/HOW_TO_RUN.md).

```powershell
# Rust workspace tests
cargo test --workspace

# Reproducible routing simulation
cargo run -p mesh-sim -- --nodes 50 --rounds 600 --seed 42

# Android native libraries
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk
cargo ndk --platform 24 -t arm64-v8a -t armeabi-v7a -t x86_64 `
  -o android/app/src/main/jniLibs `
  build --release -p mesh-ffi

# Android debug APK
Set-Location android
.\gradlew.bat :app:assembleDebug
```

The debug APK is written to:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

## Security and privacy

Lattice protects message contents with an opaque, signed, encrypted inner envelope
while exposing only the mutable outer header required for relay routing. Message
history, peers, and relay state are stored in a SQLCipher-encrypted database at
rest; its random 256-bit key and the Ed25519/X25519 identity seeds are wrapped by
an Android Keystore AES-GCM key.

Lattice does **not** claim to be unhackable. There is still no forward secrecy,
group key ratchet, or cryptographic revocation protocol, and the storage/crypto
and hardening paths have not had an independent security review. Relay-visible
metadata, physical device compromise, malicious recipients, group-member
visibility, clipboard leakage, operating-system background limits, and denial of
service remain relevant risks.

Read the [Security model](docs/SECURITY.md) before using Lattice for sensitive
communication.

## Project status

### Implemented

- Rust protocol, crypto, persistence, routing, FFI, and simulator crates
- Android dual-role BLE transport and foreground mesh service
- Direct messages, acknowledgements, store-and-forward relay, and identity persistence
- QR verification and safety-number workflows
- First-run onboarding, local profile, contact info, and group info
- Rich chat: photos, GIF stickers, emoji, location, live location, and reactions
- Multiple local groups with per-group chats
- Offline identity recovery codes with destructive restore
- SQLCipher-encrypted at-rest persistence with Android Keystore-wrapped keys
- Hardened GitHub-backed in-app update path with package/signature verification

### Planned

- Destination-aware forwarding to reduce epidemic replication cost
- Wi-Fi bulk transport and larger file attachments
- Sender-key or MLS-style groups with cryptographic membership, ordering, and forward secrecy
- Identity-key rotation/revocation and forward-secret session ratchets
- Relay quotas/rate limits, capability negotiation, and adversarial/fuzz testing
- Expanded physical-device BLE reliability matrix and storage-usage UI
- iOS transport and background restoration

## Documentation

| Guide | What it covers |
| --- | --- |
| [Android setup and installation](android/HOW_TO_RUN.md) | Prerequisites, native builds, installation, permissions, and troubleshooting |
| [System architecture](docs/ARCHITECTURE.md) | Modules, message flow, wire format, sealed envelopes, persistence, and routing |
| [Security model](docs/SECURITY.md) | Cryptographic protections, identity verification, metadata boundaries, and limitations |
| [Feature status](docs/FEATURE_STATUS.md) | Implemented hardening, remaining gaps, and validation scope |
| [Testing and validation](docs/TESTING.md) | Rust tests, simulator scenarios, recorded metrics, and device checklists |
| [Obsidian Grid design system](docs/DESIGN.md) | Visual principles, color tokens, icons, screen rules, and accessibility |

---

<div align="center">

**Lattice — when the network disappears, the conversation doesn't.**

</div>
