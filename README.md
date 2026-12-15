<div align="center">

# Lattice

### Private messaging for disconnected environments.

**Nearby delivery over Bluetooth. Store-and-forward when contacts are out of range.<br>
End-to-end sealed messages, verifiable identities, and no internet dependency.**

[![Rust 1.89+](https://img.shields.io/badge/Rust-1.89%2B-11151B?logo=rust&logoColor=white)](https://www.rust-lang.org/)
[![Android SDK 35](https://img.shields.io/badge/Android-SDK%2035-11151B?logo=android&logoColor=32D583)](android/HOW_TO_RUN.md)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-11151B?logo=jetpackcompose&logoColor=00D5E8)](android/HOW_TO_RUN.md)
[![Offline first](https://img.shields.io/badge/Network-Offline--first-11151B?logo=bluetooth&logoColor=8B7BFF)](docs/ARCHITECTURE.md)

<img src="showcase/lattice_showcase.png" alt="Lattice Chats, conversation, and Network screens" width="1200">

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

## Documentation

| Guide | What it covers |
| --- | --- |
| [Android setup and installation](android/HOW_TO_RUN.md) | Prerequisites, native builds, Android Studio, installation, and troubleshooting |
| [System architecture](docs/ARCHITECTURE.md) | Modules, message flow, wire format, sealed envelopes, persistence, and routing |
| [Security model](docs/SECURITY.md) | Cryptographic protections, identity verification, metadata boundaries, and limitations |
| [Testing and validation](docs/TESTING.md) | Rust tests, simulator scenarios, recorded metrics, and physical-device checklists |

## Why Lattice

| Capability | Implementation |
| --- | --- |
| **Nearby messaging** | Dual-role Android BLE transport with GATT connections, MTU negotiation, and fragmentation |
| **Delayed delivery** | Store-and-forward DTN bundles with custody, expiry, acknowledgements, and anti-entropy sync |
| **Private content** | X25519 key agreement, ChaCha20-Poly1305 authenticated encryption, and Ed25519 signatures |
| **Verifiable identity** | Persistent device identity, trust-on-first-use state, QR verification, and safety numbers |
| **Sender confidentiality** | Sender identity and signature are carried inside the sealed inner envelope |
| **Understandable delivery** | Distinct sent, waiting, delivered, and expired states rather than ambiguous offline behavior |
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
│   ├── store/          BundleStore abstraction, memory backend, SQLCipher schema
│   ├── dtn/            Routing, deduplication, custody, priority, and eviction
│   ├── sim/            Deterministic multi-node network simulator
│   └── ffi/            Plain C ABI used by the Android shell
├── android/            Kotlin app, Compose UI, BLE transport, foreground service
├── showcase/           Product UI showcase and generated preview image
└── docs/               Architecture, security, and validation guides
```

## Quick start

### Prerequisites

- **Rust 1.89 or newer**, installed through `rustup`
- For Android: **JDK 17**, Android SDK Platform 35, an Android NDK, and `cargo-ndk`
- For optional SQLCipher tests: a working native C build environment

### Build and test the Rust workspace

```powershell
# Fast workspace tests; SQLCipher is optional.
cargo test --workspace

# Formatting and lint checks.
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings

# Reproducible routing simulation.
cargo run -p mesh-sim -- --nodes 50 --rounds 600 --seed 42
```

Optional encrypted-persistence tests build vendored OpenSSL and can take several
minutes on their first run:

```powershell
cargo test -p mesh-store --features sqlcipher
```

### Build the Android application

Build the Rust JNI library before opening or assembling the Android project. From
the repository root:

```powershell
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk

cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 `
  -o android/app/src/main/jniLibs `
  build --release -p mesh-ffi

Set-Location android
.\gradlew.bat :app:assembleDebug
```

The debug APK is written to:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

For NDK selection, Android Studio setup, device permissions, installation, and
troubleshooting, follow the [Android guide](android/HOW_TO_RUN.md).

## Android experience

The interface is designed to make an unusual transport feel familiar without
hiding the consequences of disconnected delivery.

- **Chats, People, Network, Groups, and Settings** provide clear primary
  destinations.
- **Conversation-first hierarchy** prioritizes identity, message previews, time,
  and availability instead of packet telemetry.
- **Progressive detail** keeps packet IDs, TTL, MTU, custody, and routing metadata
  inside Message details and the Network screen.
- **Interactive network exploration** distinguishes connected, nearby, and cached
  peers and exposes an explicit Message action for a selected device.
- **Accessible status communication** pairs color with icons and text, uses
  44–48 dp primary touch targets, and respects Android's Remove animations setting.

### Delivery language

| UI state | Meaning |
| --- | --- |
| **Sent · awaiting receipt** | A direct message was sent, but its acknowledgement has not arrived |
| **Waiting for connection** | The bundle is stored locally and can travel after a later contact |
| **Delivered** | Lattice received the recipient's delivery acknowledgement |
| **Expired before delivery** | The bundle reached its age or hop limit before acknowledgement |

Delivery states describe transport, **not whether a person has read a message**.
Media attachments are not enabled yet; the composer states this explicitly rather
than simulating a successful upload.

## Security at a glance

Lattice protects message contents with an opaque, signed, encrypted inner envelope
while exposing only the mutable outer header required for relay routing. QR safety
numbers help users detect identity substitution, and device storage is designed to
be protected by platform key-wrapping mechanisms.

Lattice does **not** claim to be “unhackable.” Relay-visible metadata, physical
device compromise, malicious recipients, operating-system behavior, and denial of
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
- QR verification and safety-number workflows
- Conversation, contact, group-broadcast, network, and administrative UI surfaces

### Planned

- Destination-aware forwarding to reduce epidemic replication cost
- Wi-Fi bulk transport and encrypted media attachments
- Sender-key groups with explicit membership and ordering semantics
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
